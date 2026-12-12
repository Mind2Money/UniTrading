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
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class NativeHistoricalCalendarRegressionTest {
    private fun stamp(value: String) = Instant.parse(value).toEpochMilliseconds()
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    private class Store(private val disk: CandleCacheStore? = null) : CandleCacheStore {
        val rows = mutableMapOf<String, String>()
        var readBytes = 0L
        var writeBytes = 0L
        override suspend fun tail(key: String, limit: Int): String? =
            (if (disk == null) rows[key]?.takeLast(limit) else disk.tail(key, limit))?.also { readBytes += it.encodeToByteArray().size }
        override suspend fun read(key: String): String? =
            (if (disk == null) rows[key] else disk.read(key))?.also { readBytes += it.encodeToByteArray().size }
        override suspend fun write(key: String, value: String) {
            disk?.write(key, value)
            writeBytes += value.encodeToByteArray().size
            rows[key] = value
        }
        override suspend fun update(key: String, transform: (String?) -> String?) {
            if (disk == null) return super.update(key, transform)
            disk.update(key) { prior ->
                readBytes += prior?.encodeToByteArray()?.size ?: 0
                transform(prior)?.also { writeBytes += it.encodeToByteArray().size; rows[key] = it }
            }
        }
        override suspend fun keys(prefix: String) = disk?.keys(prefix) ?: rows.keys.filter { it.startsWith(prefix) }
        override suspend fun delete(key: String) { disk?.delete(key); rows.remove(key) }
    }

    private inner class Market(private val scope: TestScope, val root: String = "ES", val store: Store = Store(),
        private val multiRoll: Boolean = false, private val missingVolume: LocalDate? = null,
        private val earlierQuarter: Boolean = false, private val dayOfMonth: Int = if (multiRoll) 16 else 10,
        private val includeDatedFront: Boolean = false, private val capacity: Int = 100, private val visibleBars: Int = 100, private val dense: Boolean = false) {
        val alias = "${root}1!"
        private val exchange = requireNotNull(nativeFuturesRule(root)).exchange
        val active = if (multiRoll) "${root}H7" else when (root) { "CL" -> "CLF7"; "GC" -> "GCG7"; else -> "${root}Z6" }
        val next = if (multiRoll) "${root}M7" else when (root) { "CL" -> "CLG7"; "GC" -> "GCJ7"; else -> "${root}H7" }
        private val expiry = if (multiRoll) "2027-03-19" else when (root) { "CL" -> "2026-12-21"; "GC" -> "2027-02-24"; else -> "2026-12-18" }
        private val nextExpiry = if (multiRoll) "2027-06-18" else when (root) { "CL" -> "2027-01-20"; "GC" -> "2027-04-28"; else -> "2027-03-19" }
        private val product = FuturesProductId(exchange, root, "America/Chicago")
        private val historyDays = if (multiRoll) generateSequence(if (earlierQuarter) LocalDate(2026, 5, 27) else LocalDate(2026, 8, 10)) { it.plus(1, DateTimeUnit.DAY) }
            .takeWhile { it <= LocalDate(2026, 12, dayOfMonth) }.filter { reviewedGlobexSession(product, it) != null }.toList()
        else listOf(1, 2, 3, 4, 7, 8, 9, 10).map { LocalDate(2026, 12, it) }
        private val hour = Timeframe.H1.millis
        val chartRequests = mutableListOf<Pair<String, String>>()
        private val clockOrigin = scope.testScheduler.currentTime
        fun now() = stamp("2026-12-${dayOfMonth.toString().padStart(2, '0')}T22:30:00Z") + scope.testScheduler.currentTime - clockOrigin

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
            if (includeDatedFront) referenceFixtures.putAll(mapOf(
                "contractMaturity/deps?masterid=500" to JsonArray(listOf(month(601, expiry), month(602, nextExpiry), month(603, "2026-12-18"))),
                "contract/ldeps?masterids=601,602,603" to JsonArray(listOf(a, b, retired[0])),
                "tradingSession/ldeps?masterids=601,602,603" to hours,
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
                val limit = range.long("asMuchAsElements")?.toInt()?.coerceIn(1, 8000) ?: 8000
                val selectedDays = if (dense && !daily && from == 0L) historyDays.takeLast(15) else historyDays
                val generated = selectedDays.flatMap { day ->
                    if (daily && day == missingVolume && symbol == "503") return@flatMap emptyList()
                    val session = requireNotNull(reviewedGlobexSession(product, day))
                    val times = when {
                        daily -> listOf(nativeDateStamp(day))
                        dense -> {
                            val step = requireNotNull(request.getValue("chartDescription").jsonObject.long("elementSize")) * Timeframe.M1.millis
                            val first = session.opensAt + ((maxOf(from, session.opensAt) - session.opensAt + step - 1) / step) * step
                            generateSequence(first) { it + step }.takeWhile { it < session.closesAt && it <= until }.filter(session::contains).toList()
                        }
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
                }
                JsonArray(if (dense) generated.takeLast(limit) else generated)
            }
        }

        fun adapter(): TradovateBroker {
            val session = TradovateSession(TradovateEnvironment.DEMO, "synthetic-calendar-fixture-token", null, 42, "fixture", 4_102_444_800_000)
            val background = scope.backgroundScope.coroutineContext
            val brokerScope = CoroutineScope(background + SupervisorJob(background[Job]))
            return TradovateBroker(session, wire, brokerScope, now = ::now, candleCacheStore = store, chartCacheBars = visibleBars, chartCacheCapacity = capacity)
        }

        suspend fun open(): TradovateBroker {
            val broker = adapter()
            broker.connect()
            broker.configureNativeFutures(NativeFuturesMode.UNADJUSTED, false)
            return broker
        }

        suspend fun connect(): TradovateBroker {
            val broker = open()
            broker.watch(alias, Timeframe.H1)
            scope.advanceTimeBy(10_000)
            scope.runCurrent()
            assertEquals(active, broker.nativeStatus(alias)?.active?.symbol, broker.nativeStatus(alias)?.detail)
            return broker
        }
    }

    fun nativeStartupBenchmark() = runTest {
        val frame = Timeframe.H1
        suspend fun sample(scenario: String, market: Market, charts: List<Timeframe> = listOf(frame), backfill: Boolean = false) {
            val disk = market.store
            disk.rows.remove(NATIVE_HISTORY_DIAGNOSTICS)
            val broker = market.open()
            val start = TimeSource.Monotonic.markNow()
            val watch = testScheduler.currentTime
            val beforeReads = disk.readBytes
            val beforeWrites = disk.writeBytes
            val beforeCalls = market.wire.requests.size
            broker.watchAll(charts.map { market.alias to it })
            var firstUs: Long? = null
            var firstVirtual: Long? = null
            var completeUs: Long? = null
            var completeVirtual: Long? = null
            var polls = 0
            while (start.elapsedNow().inWholeMilliseconds < 6_000 && polls++ < 1_200 && completeUs == null) {
                advanceTimeBy(100)
                runCurrent()
                if ((testScheduler.currentTime - watch) % 500L == 0L) withContext(Dispatchers.Default) { delay(1) }
                val chart = broker.nativeChartSnapshot(market.alias, frame, NativeFuturesMode.UNADJUSTED)
                if (chart?.candles?.isNotEmpty() == true && firstUs == null) {
                    firstUs = start.elapsedNow().inWholeMicroseconds
                    firstVirtual = testScheduler.currentTime - watch
                }
                if (chart?.candles?.size == 100 && chart.version.ready && charts.all { period ->
                        broker.nativeChartSnapshot(market.alias, period, NativeFuturesMode.UNADJUSTED)?.let {
                            it.version.ready && it.candles.isNotEmpty()
                        } == true
                    }) {
                    completeUs = start.elapsedNow().inWholeMicroseconds
                    completeVirtual = testScheduler.currentTime - watch
                }
            }
            if (firstUs == null || completeUs == null) {
                val snapshot = broker.nativeChartSnapshot(market.alias, frame, NativeFuturesMode.UNADJUSTED)
                val diagnostics = disk.rows[NATIVE_HISTORY_DIAGNOSTICS]?.let { Json.parseToJsonElement(it).jsonArray }
                val attempts = diagnostics.orEmpty().takeLast(12)
                error("$scenario startup stalled with ${snapshot?.candles?.size} bars, ${snapshot?.version}, " +
                    "${broker.nativeStatus(market.alias)?.detail}\n${attempts.joinToString("\n")}")
            }
            val confirmed = if (market.now() < stamp("2026-12-11T00:00:00Z")) "ESZ6" else market.active
            assertEquals(confirmed, broker.nativeStatus(market.alias)?.active?.symbol, scenario)
            println("NATIVE_STARTUP_SAMPLE " + buildJsonObject {
                put("scenario", scenario); put("firstUs", firstUs); put("defaultUs", completeUs)
                put("firstVirtualMs", firstVirtual); put("defaultVirtualMs", completeVirtual)
                put("restRequests", market.wire.requests.size - beforeCalls); put("chartRequests", market.chartRequests.size)
                put("readBytes", disk.readBytes - beforeReads); put("writeBytes", disk.writeBytes - beforeWrites)
            })
            // Let the queued persistence finish outside the measured paint interval before reopening the store.
            repeat(4) { advanceTimeBy(100); withContext(Dispatchers.Default) { delay(2) }; runCurrent() }
            if (backfill) {
                val from = stamp("2026-08-13T00:00:00Z")
                val until = stamp("2026-10-15T00:00:00Z")
                var page: HistoricalRangeResult? = null
                repeat(4) {
                    if ((page?.candles?.size ?: 0) < 500) {
                        // Like the chart, keep the requested range if an in-flight source repair changes the basis.
                        val work = async { broker.historicalRange(market.alias, frame, from, until) }
                        advanceTimeBy(35_000)
                        page = work.await()
                    }
                }
                assertTrue((page?.candles?.size ?: 0) >= 500, "benchmark backfill: ${page?.status} ${page?.warning}")
                repeat(4) { advanceTimeBy(100); withContext(Dispatchers.Default) { delay(2) }; runCurrent() }
            }
            broker.disconnect()
            runCurrent()
        }
        repeat(8) {
            val disk = Store()
            val cold = Market(this, store = disk, multiRoll = true, earlierQuarter = true, capacity = 10_000)
            sample("cold", cold)
            val rawOnly = Store().also { target -> target.rows.putAll(disk.rows.filterKeys { key -> !key.startsWith("native-continuous-v1-") }) }
            sample("raw-only", Market(this, store = rawOnly, multiRoll = true, earlierQuarter = true, capacity = 10_000))
            sample("restart", Market(this, store = disk, multiRoll = true, earlierQuarter = true, capacity = 10_000))
            val away = Store().apply { rows.putAll(disk.rows) }
            sample("offline-two-days", Market(this, store = away, multiRoll = true, earlierQuarter = true, dayOfMonth = 18, capacity = 10_000))
            sample("two-charts", Market(this, multiRoll = true, earlierQuarter = true, capacity = 10_000), listOf(frame, Timeframe.D1))
            val rolled = Store()
            sample("roll-seed", Market(this, store = rolled, multiRoll = true, earlierQuarter = true,
                dayOfMonth = 10, includeDatedFront = true, capacity = 10_000))
            sample("offline-roll", Market(this, store = rolled, multiRoll = true, earlierQuarter = true, includeDatedFront = true, capacity = 10_000))
            sample("large-seed", Market(this, store = disk, multiRoll = true, earlierQuarter = true, capacity = 10_000), backfill = true)
            sample("large-history-restart", Market(this, store = disk, multiRoll = true, earlierQuarter = true, capacity = 10_000))
        }
    }

    /** Run unchanged against both production trees. Timing includes the real broker pipeline with a paced, synthetic wire. */
    /** Add a second independently numbered product to the same simulated market socket and broker instance. */
    private fun Market.attachProduct(other: Market) {
        fun renumber(value: JsonElement): JsonElement = when (value) {
            is JsonArray -> JsonArray(value.map(::renumber))
            is JsonObject -> JsonObject(value.mapValues { (key, v) ->
                if (key in setOf("id", "contractMaturityId", "productId") && v.jsonPrimitive.longOrNull?.let { it in 500L..699L } == true)
                    JsonPrimitive(v.jsonPrimitive.long + 1000L) else v
            })
            else -> value
        }
        for ((path, value) in other.wire.referenceFixtures) {
            val mapped = if ("id=" in path || "ids=" in path)
                Regex("""[0-9]+""").replace(path) { m -> if (m.value.toInt() in 500..699) (m.value.toInt()+1000).toString() else m.value }
                else path
            if (mapped != path || other.root in path) wire.referenceFixtures[mapped] = renumber(value)
        }
        val firstCharts = requireNotNull(wire.chartFixture)
        val otherCharts = requireNotNull(other.wire.chartFixture)
        wire.chartFixture = { request ->
            val sym = request.str("symbol").orEmpty()
            val id = sym.toLongOrNull()
            when {
                id != null && id in 1500L..1699L -> otherCharts(JsonObject(request + ("symbol" to JsonPrimitive(id - 1000L))))
                sym.startsWith(other.root) -> otherCharts(request)
                else -> firstCharts(request)
            }
        }
        wire.quoteFixture = { body -> (if (body.str("symbol")?.startsWith(other.root) == true) 1501L else 501L) to now() }
    }

    fun benchmark2500(pine: (List<Candle>) -> Unit, heap: () -> Long, newDisk: () -> CandleCacheStore, rounds: Int) = runTest {
        suspend fun sample(name: String, market: Market, frames: List<Timeframe>, other: Market? = null) {
            val quote = market.alias
            val series = frames.mapIndexed { i, f -> (if (i == 1 && other != null) other.alias else quote) to f }
            var peakBytes = heap()
            val store = market.store
            val begin = TimeSource.Monotonic.markNow()
            val rest = market.wire.requests.size
            val reads = store.readBytes
            val writes = store.writeBytes
            val broker = market.open()
            broker.watchAll(series)
            var verified: Long? = null
            var first: Long? = null
            var pineDone: Long? = null
            var firstBars = 0
            var firstCalls = 0
            var done = false
            repeat(1_000) {
                if (!done) {
                    runCurrent()
                    peakBytes = maxOf(peakBytes, heap())
                    val chart = broker.nativeChartSnapshot(quote, frames.first(), NativeFuturesMode.UNADJUSTED)
                    if (broker.nativeStatus(quote)?.phase == NativeRollPhase.ACTIVE && verified == null) verified = begin.elapsedNow().inWholeMicroseconds
                    if (first == null && chart?.candles?.isNotEmpty() == true) {
                        first = begin.elapsedNow().inWholeMicroseconds
                        firstBars = chart.candles.size
                        firstCalls = market.chartRequests.size + (other?.chartRequests?.size ?: 0)
                        pine(chart.candles)
                        pineDone = begin.elapsedNow().inWholeMicroseconds
                    }
                    done = series.all { (symbol, frame) -> broker.nativeChartSnapshot(symbol, frame, NativeFuturesMode.UNADJUSTED)?.let {
                        it.version.ready && it.candles.size == 2500
                    } == true }
                    if (!done) { advanceTimeBy(100); withContext(Dispatchers.Default) { delay(1) } }
                }
            }
            assertTrue(done, "$name did not return 2500 bars for $frames: ${broker.nativeChartSnapshot(quote, frames.first(), NativeFuturesMode.UNADJUSTED)?.candles?.size} status=${broker.nativeStatus(quote)} chartCalls=${market.chartRequests.takeLast(10)} traces=${store.rows[NATIVE_HISTORY_DIAGNOSTICS]?.takeLast(2000)}")
            val full = begin.elapsedNow().inWholeMicroseconds
            repeat(12) { advanceTimeBy(100); withContext(Dispatchers.Default) { delay(1) }; runCurrent() }
            println("HYBRID_PERF " + buildJsonObject {
                put("scenario", name); put("firstUs", first); put("verifiedUs", verified); put("pineReadyUs", pineDone)
                put("fullUs", full); put("firstBars", firstBars); put("firstChartCalls", firstCalls)
                put("completedBars", frames.size * 2500); put("rest", market.wire.requests.size - rest)
                put("sampledJvmHeapBytes", peakBytes); put("charts", market.chartRequests.size + (other?.chartRequests?.size ?: 0)); put("readBytes", store.readBytes - reads); put("writeBytes", store.writeBytes - writes)
            })
            broker.disconnect(); runCurrent()
        }
        fun market(disk: Store = Store(newDisk()), day: Int = 16, root: String = "ES") = Market(this, root = root, store = disk, multiRoll = true, earlierQuarter = true,
            includeDatedFront = true, dayOfMonth = day, capacity = 10_000, visibleBars = 2500, dense = true)
        repeat(rounds) {
            val disk = Store(newDisk())
            sample("cold", market(disk), listOf(Timeframe.M1))
            val l1 = Store(newDisk())
            for ((key, value) in disk.rows.toMap()) if (!key.startsWith(NATIVE_CONTINUOUS_CACHE_PREFIX)) l1.write(key, value)
            sample("L1", market(l1), listOf(Timeframe.M1))
            sample("L2", market(disk), listOf(Timeframe.M1))
            sample("two-timeframes", market(), listOf(Timeframe.M1, Timeframe.M5))
            val second = market(root = "NQ")
            val first = market().also { it.attachProduct(second) }
            sample("two-products", first, listOf(Timeframe.M1, Timeframe.M1), second)
            val offline = Store(newDisk())
            sample("before-offline", market(offline, day = 10), listOf(Timeframe.M1))
            sample("offline-roll", market(offline), listOf(Timeframe.M1))
        }
    }

    @Test fun coldDefaultWindowPublishesVisibleCandlesBeforeDefaultHistory() = runTest {
        val market = Market(this, multiRoll = true, capacity = 10_000, visibleBars = 2_500)
        val broker = market.open()
        broker.watch(market.alias, Timeframe.H1)
        fun trace() = market.store.rows[NATIVE_HISTORY_DIAGNOSTICS]?.let {
            Json.parseToJsonElement(it).jsonArray.map { row -> row.jsonObject }
        }.orEmpty()
        repeat(56) {
            if (trace().none { it.str("stage") == "recent" && (it.long("published") ?: 0L) > 0 }) {
                advanceTimeBy(500); withContext(Dispatchers.Default) { delay(2) }; runCurrent()
            }
        }
        val events = trace().filter { it.str("stage") in setOf("first-visible", "recent") }
        assertEquals(listOf("first-visible", "recent"), events.take(2).map { it.str("stage") })
        val visible = assertNotNull(events.first().long("published"))
        val full = assertNotNull(events[1].long("published"))
        assertTrue(visible in 1 until full)
        assertTrue(broker.nativeChartSnapshot(market.alias, Timeframe.H1, NativeFuturesMode.UNADJUSTED)?.version?.ready == true)
        broker.disconnect()
    }

    @Test fun savedCacheIsDisplayOnlyBeforeAnySocketOrCurrentContractConfirmation() = runTest {
        val disk = Store()
        val cold = Market(this, store = disk, multiRoll = true)
        val first = cold.connect()
        val mode = NativeFuturesMode.UNADJUSTED
        val frame = Timeframe.H1
        var attempts = 0
        while (disk.rows.keys.none { it.startsWith(NATIVE_CONTINUOUS_CACHE_PREFIX) && "-index-" in it } && attempts++ < 60) {
            advanceTimeBy(500)
            withContext(Dispatchers.Default) { delay(2) }
            runCurrent()
        }
        assertTrue(disk.rows.keys.any { it.startsWith(NATIVE_CONTINUOUS_CACHE_PREFIX) && "-index-" in it })
        val confirmed = assertNotNull(first.nativeChartSnapshot(cold.alias, frame, mode))
        assertTrue(confirmed.version.ready && confirmed.candles.isNotEmpty())
        first.disconnect()
        runCurrent()

        val reopened = Market(this, store = disk, multiRoll = true)
        val connection = reopened.adapter()
        connection.configureNativeFutures(mode, false)
        connection.watch(reopened.alias, frame)
        runCurrent()
        val cached = assertNotNull(connection.nativeChartSnapshot(reopened.alias, frame, mode))
        assertEquals(confirmed.candles, cached.candles)
        assertNotNull(cached.version.cachedThrough)
        assertFalse(cached.version.ready)
        assertNull(connection.nativeHistoryVersion(reopened.alias))
        assertNull(connection.nativeStatus(reopened.alias)?.executionPin(reopened.alias, "100"))
        assertTrue(connection.nativeChartSnapshot(reopened.alias, frame, NativeFuturesMode.BACK_ADJUSTED)?.candles.orEmpty().isEmpty())
        assertTrue(reopened.wire.requests.isEmpty() && reopened.wire.socketUrls.isEmpty())

        connection.connect()
        repeat(32) {
            if (connection.nativeChartSnapshot(reopened.alias, frame, mode)?.version?.ready != true) {
                advanceTimeBy(500)
                withContext(Dispatchers.Default) { delay(2) }
                runCurrent()
            }
        }
        assertTrue(connection.nativeChartSnapshot(reopened.alias, frame, mode)?.version?.ready == true)
        assertEquals(cold.active, connection.nativeStatus(reopened.alias)?.active?.symbol)
        assertTrue(reopened.wire.requests.none { it.path.startsWith("order/") })
        connection.disconnect()
    }

    @Test fun archivedCrudeUsesOfficialChartPagesButNeverOfficialOrdersOrReplayOwners() = runTest {
        val market = Market(this, "CL")
        val chart = requireNotNull(market.wire.chartFixture)
        val alias = json("""{"id":901,"name":"@CL","contractMaturityId":902}""")
        for (name in listOf("@CL", "%40CL")) market.wire.referenceFixtures["contract/find?name=$name"] = alias
        market.wire.referenceFixtures["contractMaturity/item?id=902"] = json("""{"id":902,"productId":500}""")
        val product = FuturesProductId("NYMEX", "CL", "America/Chicago")
        val sessions = (0..52).mapNotNull { reviewedGlobexSession(product, LocalDate(2026, 11, 1).plus(it, DateTimeUnit.DAY)) }
        var officialCharts = 0
        market.wire.chartFixture = { request ->
            if (request.str("symbol") != "@CL") chart(request) else {
                officialCharts++
                val daily = request["chartDescription"]!!.jsonObject.str("underlyingType") == "DailyBar"
                val range = request["timeRange"]!!.jsonObject
                val from = range.str("asFarAsTimestamp")?.let(::stamp) ?: 0
                val until = range.str("closestTimestamp")?.let(::stamp) ?: market.now()
                JsonArray(sessions.flatMap { day ->
                    val times = if (daily) listOf(nativeDateStamp(day.tradingDate)) else
                        generateSequence(day.opensAt) { it + Timeframe.H1.millis }.takeWhile { it < day.closesAt }.filter(day::contains).toList()
                    times.filter { it in from..until }.map { t ->
                        json("""{"timestamp":"${Instant.fromEpochMilliseconds(t)}","open":70,"high":72,"low":68,"close":71,"upVolume":27,"downVolume":13}""")
                    }
                })
            }
        }
        val broker = market.connect()
        val from = stamp("2026-11-16T00:00:00Z")
        val until = stamp("2026-11-21T00:00:00Z")
        val raw = broker.historicalRange(market.alias, Timeframe.H1, from, until)
        assertTrue(raw.candles.size > 80, "warning=${raw.warning}, status=${raw.status}, officialCalls=$officialCharts")
        assertTrue(raw.candles.all { it.close == 71_000_000L && it.volume == 40L })
        assertEquals("@CL", broker.nativeDisplayedHistory(market.alias)?.officialSymbol)
        broker.configureNativeFutures(NativeFuturesMode.BACK_ADJUSTED, false)
        advanceTimeBy(12_000); runCurrent()
        val adjusted = broker.historicalRange(market.alias, Timeframe.H1, from, until)
        assertEquals(raw.candles.map { it.shiftPrices(5_925_000_000L - 71_000_000L) }, adjusted.candles)
        val prefixRequests = officialCharts
        val strict = assertNotNull(broker.nativeHistory(market.alias, Timeframe.H1, from, until, true))
        assertNull(strict.official)
        assertTrue(strict.sourceBars.isEmpty())
        assertEquals(prefixRequests, officialCharts)
        assertEquals("CLF7", broker.nativeStatus(market.alias)?.active?.symbol)
        assertTrue(market.wire.requests.none { it.path.startsWith("order/") })
        broker.disconnect()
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
