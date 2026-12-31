package com.unitrading.tradovate

import com.unitrading.broker.Candle
import com.unitrading.broker.RangeSeries
import com.unitrading.broker.RangeCandle
import com.unitrading.broker.RangeHistoryCache
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

private const val CACHE_NOW = 1_798_589_000_000L
private const val BAR_STEP = 300_000L
private const val NAMESPACE = "v2-demo-42"

@OptIn(ExperimentalCoroutinesApi::class)
class IncrementalChartTest {

    private val seconds = "MESZ6" to Timeframe.ofSeconds(1)
    private suspend fun secondsStore(age: Int, depth: Int, capacity: Int = depth): Store {
        val store = Store()
        val bars = List(depth) { i -> Candle(CACHE_NOW - (age + depth - 1 - i) * 1000L,
            5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5) }
        CandleCache(store, NAMESPACE, capacity).write(seconds, bars)
        return store
    }

    @Test fun secondsSnapshotRequiresEveryNativeTimestampAndAnEndMarker() = runTest {
        val expected = (0..3).map { CACHE_NOW - (3 - it) * 1000L }
        for (mode in listOf("joined", "shared", "ambiguous", "hole", "duplicate", "late", "noAnchor")) {
            val wire = Wire().apply { automatic = false; sameId = mode == "shared" || mode == "ambiguous" }
            val broker = ready(wire, secondsStore(3, 12), cacheBars = 12)
            try {
                broker.watchIntraday(List(4) { seconds }, emptySet(), setOf(seconds), emptySet())
                runCurrent()
                assertEquals(4L, lastRange(wire).long("asMuchAsElements"))
                val live = wire.liveId
                val initial = wire.liveHistoricalId
                val sample = when (mode) {
                    "duplicate" -> expected.toMutableList().also { it[2] = it[1] }
                    "hole" -> expected - expected[1]
                    "noAnchor" -> expected.drop(1)
                    else -> expected
                }
                wire.bars(live, CACHE_NOW, "5501.50", "s")
                sample.reversed().forEach { wire.bars(initial, it, source = if (mode == "ambiguous") null else "db") }
                runCurrent()
                // An unmarked shared packet cannot prove a join, even before EOH.
                assertEquals(if (mode == "ambiguous") 2 else 1, wire.charts.size, mode)
                if (mode == "late") advanceTimeBy(CHART_JOIN_HOLD_MS + 1) else wire.eoh(initial)
                runCurrent()
                val matched = mode in listOf("joined", "shared")
                assertEquals(if (matched) 1 else 2, wire.charts.size, mode)
                if (!matched) {
                    val gap = wire.historicalId
                    assertEquals(Instant.fromEpochMilliseconds(expected.first()).toString(), lastRange(wire).str("asFarAsTimestamp"))
                    wire.page(gap, expected)
                    wire.eoh(gap)
                    wire.bars(initial, expected.first(), "5501.75", "db")
                    wire.eoh(initial)
                    runCurrent()
                }
                repeat(12) {
                    broker.watchIntraday(List(2) { seconds }, emptySet(), if (it % 2 == 0) setOf(seconds) else emptySet(), emptySet())
                    runCurrent()
                }
                assertEquals(if (matched) 1 else 2, wire.charts.size, mode)
                assertFalse(live.toString() in wire.cancelled)
                val bars = broker.history(seconds.first, seconds.second)
                assertEquals(expected, bars.takeLast(4).map { it.timeMs })
                assertEquals(5_501_500_000L, bars.last().close)
                assertEquals(5_500_250_000L, bars.takeLast(4).first().close)
            } finally { broker.disconnect(); runCurrent() }
        }
    }

    @Test fun fullSecondsWindowStaysLiveWithoutSavingOrRepeatingTheOldGap() = runTest {
        val store = secondsStore(3000, 1, 12)
        val disk = CandleCache(store, NAMESPACE, 12)
        val old = disk.read(seconds, CACHE_NOW)
        val wire = Wire().apply {
            serverBars = (0..16).map { CACHE_NOW - 1000L * it }
            pageLimit = 4
        }
        val broker = ready(wire, store, cacheBars = 8, capacity = 12, automaticLimit = 8) { CACHE_NOW + currentTime }
        try {
            broker.watchAll(listOf(seconds, seconds)); runCurrent()
            val live = wire.liveId
            assertEquals(4, wire.charts.size, "one live request and three gap pages")
            repeat(20) {
                advanceTimeBy(25_000)
                wire.bars(live, CACHE_NOW + currentTime, "5501.25")
                runCurrent()
                broker.watchWithPine(listOf(seconds, seconds), emptySet(), setOf(seconds))
                runCurrent()
            }
            assertEquals(4, wire.charts.size)
            assertEquals(1, wire.liveSubscriptions.size)
            assertFalse(live.toString() in wire.cancelled)
            val shown = broker.history(seconds.first, seconds.second)
            assertEquals(8, shown.size)
            assertTrue(shown.all { it.timeMs > old.last().timeMs })
            assertEquals(CACHE_NOW + currentTime, shown.last().timeMs)
            assertEquals(old, disk.read(seconds, CACHE_NOW + currentTime))
            broker.watchAll(emptyList()); runCurrent()
            assertEquals(1, wire.cancelled.count { it == live.toString() })
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun secondPagePenaltyResumesTheExactCursorAndNeverReplaysARemovedChart() = runTest {
        for (remove in listOf(false, true)) {
            val wire = Wire().apply {
                serverBars = (0..9).map { CACHE_NOW - it * 1000L }
                pageLimit = 4
                penalize = setOf(3, 4)
            }
            val broker = ready(wire, secondsStore(9, 1, 20), cacheBars = 20,
                budgets = TradovateRequestBudgets(testScheduler.timeSource)) { CACHE_NOW + currentTime }
            try {
                broker.watchAll(listOf(seconds, seconds)); runCurrent()
                assertEquals(3, wire.charts.size)
                val live = wire.liveId
                wire.bars(live, CACHE_NOW, "5501.25")
                runCurrent()
                advanceTimeBy(999); runCurrent()
                assertEquals(3, wire.charts.size)
                advanceTimeBy(2); runCurrent()
                assertEquals(4, wire.charts.size)
                assertNotNull(wire.charts[3]["p-ticket"])
                if (remove) broker.watchAll(emptyList()) else repeat(5) { broker.watchAll(listOf(seconds)) }
                runCurrent()
                advanceTimeBy(900); runCurrent()
                assertEquals(4, wire.charts.size)
                advanceTimeBy(4000); runCurrent()
                if (remove) {
                    assertEquals(4, wire.charts.size)
                    assertTrue(live.toString() in wire.cancelled)
                } else {
                    assertEquals(6, wire.charts.size)
                    assertEquals(wire.charts[2], wire.charts[4], "resume only the rejected page without an old ticket")
                    assertEquals(1, wire.charts.count { it == wire.charts[1] })
                    assertFalse(live.toString() in wire.cancelled)
                    val bars = broker.history(seconds.first, seconds.second)
                    assertEquals(wire.serverBars!!.sorted(), bars.map { it.timeMs })
                    assertEquals(5_501_250_000L, bars.last().close)
                }
            } finally { broker.disconnect(); runCurrent() }
        }
    }

    @Test fun missingGapEndRetiresOnlyTheTimedOutHistoryAndIgnoresLateData() = runTest {
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, secondsStore(3, 1, 20), cacheBars = 20) { CACHE_NOW + currentTime }
        try {
            broker.watchAll(listOf(seconds)); runCurrent()
            val live = wire.liveId
            val gap = wire.historicalId
            wire.bars(gap, CACHE_NOW - 2000)
            runCurrent()
            advanceTimeBy(25_000)
            wire.bars(live, CACHE_NOW + currentTime, "5501.75")
            runCurrent()
            assertEquals(2, wire.charts.size)
            advanceTimeBy(7000); runCurrent()
            assertEquals(3, wire.charts.size)
            assertEquals(1, wire.liveSubscriptions.size)
            assertTrue(gap.toString() in wire.cancelled)
            assertFalse(live.toString() in wire.cancelled)
            wire.bars(gap, CACHE_NOW - 2000, "5501.50")
            wire.eoh(gap)
            wire.page(wire.historicalId, listOf(CACHE_NOW - 3000, CACHE_NOW))
            wire.eoh()
            runCurrent()
            val bars = broker.history(seconds.first, seconds.second)
            assertTrue(bars.none { it.timeMs == CACHE_NOW - 2000 })
            assertEquals(5_501_750_000L, bars.last().close)
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun silentVenueDoesNotCauseEndlessSecondsReconnectsOrSaveAPartialPage() = runTest {
        val store = secondsStore(4, 1, 20)
        val cache = CandleCache(store, NAMESPACE, 20)
        val old = cache.read(seconds, CACHE_NOW)
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, store, cacheBars = 20) { CACHE_NOW + currentTime }
        try {
            broker.watchAll(listOf(seconds)); runCurrent()
            val live = wire.liveId
            val gap = wire.historicalId
            wire.bars(gap, CACHE_NOW - 1000)
            runCurrent()
            advanceTimeBy(600_000); runCurrent()
            assertEquals(2, wire.charts.size)
            assertTrue(gap.toString() in wire.cancelled)
            assertFalse(live.toString() in wire.cancelled)
            assertEquals(old, cache.read(seconds, CACHE_NOW + currentTime))
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun secondsTailWaiterSurvivesImmediatePanelReattachment() = runTest {
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, secondsStore(3, 12), cacheBars = 12)
        try {
            broker.watchAll(listOf(seconds)); runCurrent()
            val live = wire.liveId
            broker.watchAll(emptyList())
            broker.watchAll(listOf(seconds))
            runCurrent()
            advanceTimeBy(CHART_JOIN_HOLD_MS + 1); runCurrent()
            assertEquals(2, wire.charts.size)
            assertNotNull(lastRange(wire).str("asFarAsTimestamp"))
            assertFalse(live.toString() in wire.cancelled)
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun closedPineSecondsCanJoinALargerNativeReadAfterTheFirstCallerLeaves() = runTest {
        val times = List(20) { CACHE_NOW - (30L - it) * 1000 }
        val wire = Wire().apply { serverBars = times; replyGate = CompletableDeferred() }
        val broker = ready(wire)
        try {
            val owner = async { broker.historicalRange(seconds.first, seconds.second, times.first(), times.last() + 1000) }
            runCurrent()
            val peers = List(4) { async { broker.pineHistory(seconds.first, seconds.second, times[2], times[19]) } }
            runCurrent()
            owner.cancel()
            wire.replyGate!!.complete(Unit)
            val results = peers.awaitAll()
            assertEquals(1, wire.charts.size)
            assertTrue(results.all { it.cacheable && it.candles.map(Candle::timeMs) == times.subList(2, 19) })
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun failedSecondsGapRetainsLiveIdAndRepairsOnlyTheMissingHistory() = runTest {
        var clock = CACHE_NOW
        val key = "MESZ6" to Timeframe.ofSeconds(1)
        val store = Store()
        val seed = Candle(CACHE_NOW - 5000, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000)
        CandleCache(store, NAMESPACE).write(key, listOf(seed))
        val wire = Wire().apply { failBackfillAfter = 0 }
        val broker = ready(wire, store, now = { clock })
        try {
            fun watch() = broker.watch(key.first, key.second)
            watch(); runCurrent()
            assertEquals(2, wire.charts.size)
            val live = wire.liveId
            wire.bars(live, CACHE_NOW, "5501.00"); runCurrent()
            watch(); runCurrent()
            repeat(10) { watch(); runCurrent() }
            assertEquals(3, wire.charts.size)
            assertEquals(1, wire.liveSubscriptions.size)
            assertFalse(live.toString() in wire.cancelled)
            assertEquals(listOf(seed), CandleCache(store, NAMESPACE).read(key, CACHE_NOW))
            wire.bars(live, CACHE_NOW, "5501.25"); runCurrent()
            assertEquals(5_501_250_000L, broker.history(key.first, key.second).last().close)
            clock += PRELOAD_PAUSE_MS
            wire.failBackfillAfter = null
            wire.serverBars = listOf(seed.timeMs, CACHE_NOW)
            wire.bars(live, clock, "5501.50"); runCurrent()
            watch(); runCurrent()
            assertEquals(4, wire.charts.size)
            assertEquals(1, wire.liveSubscriptions.size)
            assertFalse(live.toString() in wire.cancelled)
            assertEquals(5_501_500_000L, broker.history(key.first, key.second).last().close)
            assertEquals(seed.timeMs, broker.history(key.first, key.second).first().timeMs)
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun clearingRangeDropsAllOpenSizesAndRejectsOldPackets() = runTest {
        val wire = Wire().apply {
            stableRangeIds = true
            serverBars = listOf(CACHE_NOW - 3_000, CACHE_NOW - 2_000, CACHE_NOW - 1_000)
        }
        val store = Store()
        val broker = ready(wire, store, cacheBars = 20)
        val four = RangeSeries("MESZ6", 4)
        val eight = RangeSeries("MESZ6", 8)
        broker.watchRangeCharts(linkedSetOf(four, eight)); runCurrent()
        assertTrue(broker.rangeCharts.value.getValue(four).candles.isNotEmpty())
        assertTrue(broker.rangeCharts.value.getValue(eight).candles.isNotEmpty())
        val oldIds = wire.liveSubscriptions.map { it.third }
        store.values.keys.removeAll { "-4d45535a36-" in it }
        wire.automatic = false
        broker.clearChartHistory(setOf("MESZ6")); runCurrent()
        assertTrue(broker.rangeCharts.value[four]?.candles.orEmpty().isEmpty())
        assertTrue(broker.rangeCharts.value[eight]?.candles.orEmpty().isEmpty())
        oldIds.forEach { wire.bars(it, CACHE_NOW - 1_000, "5501.00") }
        runCurrent()
        assertTrue(broker.rangeCharts.value[four]?.candles.orEmpty().isEmpty())
        assertTrue(broker.rangeCharts.value[eight]?.candles.orEmpty().isEmpty())
        wire.automatic = true
        broker.clearChartHistory(setOf("MESZ6")); runCurrent()
        assertTrue(broker.rangeCharts.value.getValue(four).candles.isNotEmpty())
        assertTrue(broker.rangeCharts.value.getValue(eight).candles.isNotEmpty())
        broker.disconnect(); runCurrent()
    }
    private class Store : CandleCacheStore {
        val values = mutableMapOf<String, String>()
        var fail = false
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { check(!fail); values[key] = value }
    }

    private class Wire : TradovateWire {
        val delegate = MockTradovateWire()
        val charts = mutableListOf<JsonObject>()
        val liveSubscriptions = mutableListOf<Triple<String, Long, Int>>()
        val cancelled = mutableListOf<String>()
        var sameId = false
        var automatic = true
        var replyGate: CompletableDeferred<Unit>? = null
        var cancelGate: CompletableDeferred<Unit>? = null
        var penalize = emptySet<Int>()
        var dropChartAck = false
        var dropCancelAck = false
        var earlyPackets = 0
        var marketClosed = false
        val rejectedCancellations = mutableSetOf<String>()
        private var nextId = 100
        var historicalId = 0
        var realtimeId = 0
        var liveId = 0
        var liveHistoricalId = 0
        var serverBars: List<Long>? = null
        var pageLimit = 2_000
        var stableRangeIds = false
        var failBackfillAfter: Int? = null
        private var backfillRequests = 0
        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?) =
            delegate.request(hosts, token, method, path, body)
        override suspend fun socket(url: String): TradovateWireSocket {
            val socket = delegate.socket(url)
            if (!url.contains("md")) return socket
            return object : TradovateWireSocket by socket {
                override suspend fun close() { marketClosed = true; socket.close() }
                override suspend fun send(text: String) {
                    val route = text.substringBefore('\n')
                    if (route != "md/getChart" && route != "md/cancelChart") { socket.send(text); return }
                    val requestId = text.split('\n')[1]
                    val body = Json.parseToJsonElement(text.substringAfter("\n\n")).jsonObject
                    if (route == "md/cancelChart") {
                        val subscription = body.getValue("subscriptionId").jsonPrimitive.content
                        cancelled += subscription
                        cancelGate?.await()
                        if (dropCancelAck) return
                        val status = if (subscription in rejectedCancellations) 500 else 200
                        delegate.market.queue.send("""a[{"i":$requestId,"s":$status,"d":{}}]""")
                        return
                    }
                    charts += body
                    replyGate?.await()
                    if (dropChartAck) return
                    if (charts.size in penalize) {
                        delegate.market.queue.send("""a[{"i":$requestId,"s":200,"d":{"p-ticket":"test","p-time":1}}]""")
                        return
                    }
                    val range = body.getValue("timeRange").jsonObject
                    if (range["asFarAsTimestamp"] != null && ++backfillRequests > (failBackfillAfter ?: Int.MAX_VALUE)) {
                        delegate.market.queue.send("""a[{"i":$requestId,"s":500,"d":{}}]""")
                        return
                    }
                    historicalId = nextId++
                    realtimeId = if (sameId) historicalId else nextId++
                    if (range["asMuchAsElements"] != null) {
                        liveId = realtimeId
                        liveHistoricalId = historicalId
                        liveSubscriptions += Triple(body.getValue("symbol").jsonPrimitive.content,
                            body.getValue("chartDescription").jsonObject.long("elementSize")!!, realtimeId)
                    }
                    repeat(earlyPackets) { bars(historicalId, CACHE_NOW - BAR_STEP) }
                    delegate.market.queue.send("""a[{"i":$requestId,"s":200,"d":{"historicalId":$historicalId,"realtimeId":$realtimeId}}]""")
                    if (automatic) {
                        val start = range.str("asFarAsTimestamp")?.let { Instant.parse(it).toEpochMilliseconds() } ?: 0
                        val end = range.str("closestTimestamp")?.let { Instant.parse(it).toEpochMilliseconds() } ?: CACHE_NOW
                        val count = minOf(range.long("asMuchAsElements")?.toInt() ?: Int.MAX_VALUE, pageLimit)
                        val nativeRange = body.getValue("chartDescription").jsonObject.str("elementSizeUnit") == "Range"
                        page(historicalId, (serverBars ?: listOf(CACHE_NOW - BAR_STEP)).filter { it in start..end }.sorted().takeLast(count),
                            withRangeIds = stableRangeIds && nativeRange)
                        eoh()
                    }
                }
            }
        }
        suspend fun bars(id: Int, time: Long, close: String = "5500.25", source: String? = null) {
            val status = source?.let { "\"s\":\"$it\"," } ?: ""
            delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,${status}"bars":[{"timestamp":"${Instant.fromEpochMilliseconds(time)}","open":5500,"high":5502,"low":5499,"close":$close,"upVolume":3,"downVolume":2}]}]}}]""")
        }
        /** One frame, as the real server batches a page. */
        suspend fun page(id: Int, times: List<Long>, withRangeIds: Boolean = false) {
            if (times.isEmpty()) return
            val bars = times.joinToString(",") { time ->
                val barId = if (withRangeIds) "\"barId\":\"$time\"," else ""
                """{${barId}"timestamp":"${Instant.fromEpochMilliseconds(time)}","open":5500,"high":5502,"low":5499,"close":5500.25,"upVolume":3,"downVolume":2}"""
            }
            delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"bars":[$bars]}]}}]""")
        }
        suspend fun eoh(id: Int = historicalId) { delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"eoh":true}]}}]""") }
        override fun close() = delegate.close()
    }

    private suspend fun TestScope.ready(wire: Wire, store: Store = Store(), cacheBars: Int = CHART_BARS,
        capacity: Int = cacheBars, automaticLimit: Int = Int.MAX_VALUE,
        budgets: TradovateRequestBudgets = TradovateRequestBudgets.shared, now: () -> Long = { CACHE_NOW }): TradovateBroker {
        val session = TradovateSession(TradovateEnvironment.DEMO, "synthetic-cache-test-token-123456", null, 42, "test", 4_102_444_800_000)
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]))
        return TradovateBroker(session, wire, scope, now = now, candleCacheStore = store,
            chartCacheBars = cacheBars, chartCacheCapacity = capacity, automaticHistoryLimit = automaticLimit, budgets = budgets).also { it.connect() }
    }

    private fun lastRange(wire: Wire) = wire.charts.last().getValue("timeRange").jsonObject

    @Test fun dailyAndWeeklyShareOneNativeStreamAndReplaceLiveVolume() = runTest {
        val monday = Instant.parse("2026-12-21T00:00:00Z").toEpochMilliseconds()
        val day = Timeframe.D1.millis
        val dates = listOf(0, 1, 2, 3, 7, 8).map { monday + it * day }
        val wire = Wire().apply { serverBars = dates }
        val broker = ready(wire, cacheBars = dates.size)
        val weekly = "MESZ6" to Timeframe.W1
        val daily = "MESZ6" to Timeframe.D1
        fun weeks() = broker.history(weekly.first, weekly.second)
        try {
            broker.watchIntraday(listOf(weekly, daily), emptySet(), emptySet(), emptySet()); runCurrent()
            val request = wire.charts.single().getValue("chartDescription").jsonObject
            assertEquals("DailyBar", request.str("underlyingType"))
            assertEquals(1L, request.long("elementSize"))
            assertEquals(dates, broker.history(daily.first, daily.second).map { it.timeMs })
            assertEquals(listOf(monday, monday + 7 * day), weeks().map { it.timeMs })
            assertEquals(listOf(20L, 10L), weeks().map { it.volume })
            assertSame(weeks(), weeks())
            val live = wire.liveId
            broker.watch(weekly.first, weekly.second); runCurrent()
            assertEquals(1, wire.liveSubscriptions.size)
            wire.bars(live, dates.last(), "5501.00", "s"); runCurrent()
            assertEquals(5_501_000_000L, weeks().last().close)
            assertEquals(10L, weeks().last().volume)
            wire.bars(live, monday + 9 * day, "5501.50", "s"); runCurrent()
            assertEquals(15L, weeks().last().volume)
            assertEquals(5_501_500_000L, weeks().last().close)
            wire.bars(live, monday + 14 * day, "5502", "s"); runCurrent()
            assertEquals(monday + 14 * day, weeks().last().timeMs)
            assertEquals(5L, weeks().last().volume)
            broker.watchAll(emptyList()); runCurrent()
            assertTrue(live.toString() in wire.cancelled)
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun thanksgivingWeeksAreFoldedAfterDailyPaginationAndPineUsesTheSameDates() = runTest {
        val monday = Instant.parse("2026-11-23T00:00:00Z").toEpochMilliseconds()
        val day = Timeframe.D1.millis
        val dates = listOf(0, 1, 2, 4, 7, 8, 9, 10, 11).map { monday + it * day }
        val wire = Wire().apply { serverBars = dates; pageLimit = 2 }
        val broker = ready(wire)
        try {
            val weeks = broker.historicalRange("MESZ6", Timeframe.W1, monday, monday + 14 * day)
            assertTrue(weeks.cacheable)
            assertEquals(listOf(monday, monday + 7 * day), weeks.candles.map { it.timeMs })
            assertEquals(listOf(20L, 25L), weeks.candles.map { it.volume })
            assertTrue(wire.charts.size > 1)
            assertEquals(wire.charts.size, weeks.requestStatistics?.requests)
            val second = broker.pineHistory("MESZ6", Timeframe.W1, monday + day, monday + 14 * day)
            assertEquals(weeks.candles.takeLast(1), second.candles)
            val count = wire.charts.size
            val none = broker.historicalRange("MESZ6", Timeframe.W1, monday + day, monday + 7 * day)
            assertTrue(none.candles.isEmpty())
            assertEquals(count, wire.charts.size)
            assertTrue(wire.charts.all {
                val source = it.getValue("chartDescription").jsonObject
                source.str("underlyingType") == "DailyBar" && source.long("elementSize") == 1L
            })
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun closedWeeksCanBeRestoredFromDailyCacheWithoutSavingThisWeeksPartialBar() = runTest {
        val monday = Instant.parse("2026-12-21T00:00:00Z").toEpochMilliseconds()
        val day = Timeframe.D1.millis
        val symbol = "MESZ6"
        val dates = listOf(0, 1, 2, 3, 7, 8).map { monday + it * day }
        val rows = dates.map { Candle(it, 100, 104, 99, 101, 5) }
        val store = Store()
        val disk = CandleCache(store, NAMESPACE)
        disk.write(symbol to Timeframe.D1, rows)
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, store)
        try {
            val weeks = broker.cachedHistory(symbol, Timeframe.W1)
            assertEquals(listOf(rows.first().copy(volume = 20)), weeks.candles)
            broker.watch(symbol, Timeframe.W1); runCurrent()
            val display = broker.history(symbol, Timeframe.W1)
            assertEquals(listOf(20L, 10L), display.map { it.volume })
            broker.cacheHistory(symbol, Timeframe.W1, com.unitrading.broker.CandleHistorySpan(monday, CACHE_NOW), display)
            assertEquals(weeks.candles, disk.read(symbol to Timeframe.W1, CACHE_NOW))
            assertEquals(rows, disk.read(symbol to Timeframe.D1, CACHE_NOW))
            store.values.clear()
            broker.clearChartHistory(setOf(symbol)); runCurrent()
            assertTrue(broker.history(symbol, Timeframe.W1).isEmpty())
        } finally { broker.disconnect(); runCurrent() }
    }



    private val priorDay = com.unitrading.broker.CmeElectronicSession(
        Instant.parse("2026-12-28T23:00:00Z").toEpochMilliseconds(),
        Instant.parse("2026-12-29T22:00:00Z").toEpochMilliseconds())

    @Test fun fourReadersShareEveryNativePageAndOneMayLeaveAfterAck() = runTest {
        val s = RangeSeries("MESZ6", 4)
        val wire = Wire().apply { stableRangeIds = true; serverBars = listOf(CACHE_NOW - 1000) }
        val broker = ready(wire)
        try {
            broker.watchRangeCharts(setOf(s)); runCurrent()
            val edge = broker.rangeCharts.value.getValue(s).candles
            val initial = wire.charts.size
            wire.automatic = false
            val reads = List(4) { async { broker.rangeDay(s, edge.toList(), priorDay) } }
            runCurrent()
            assertEquals(initial + 1, wire.charts.size)
            val ids = setOf(wire.historicalId.toString(), wire.realtimeId.toString())
            reads.first().cancelAndJoin()
            assertTrue(wire.cancelled.none { it in ids })
            val times = List(2_004) { priorDay.openMs + it * 1_000L }
            wire.serverBars = times
            wire.automatic = true
            wire.page(wire.historicalId, times.takeLast(2_000), true)
            wire.eoh()
            val data = reads.drop(1).awaitAll()
            assertEquals(times, data.first()?.map { it.timeMs })
            assertTrue(data.all { it == data.first() })
            assertEquals(2, wire.charts.size - initial)
            assertTrue(ids.all { id -> wire.cancelled.count { it == id } == 1 })
            assertEquals(edge, broker.rangeCharts.value.getValue(s).candles)
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun cancellingLastRangeCallerReleasesBothIdsAndANewReadCanStart() = runTest {
        val s = RangeSeries("MESZ6", 4)
        val wire = Wire().apply { stableRangeIds = true }
        val broker = ready(wire)
        try {
            broker.watchRangeCharts(setOf(s)); runCurrent()
            val edge = broker.rangeCharts.value.getValue(s).candles
            wire.automatic = false
            val reads = List(4) { async { broker.rangeDay(s, edge, priorDay) } }
            runCurrent()
            val ids = listOf(wire.historicalId.toString(), wire.realtimeId.toString())
            reads.forEach { it.cancel() }; reads.joinAll(); runCurrent()
            assertTrue(ids.all { id -> wire.cancelled.count { it == id } == 1 })
            assertFalse(wire.liveId.toString() in wire.cancelled)
            wire.automatic = true
            wire.serverBars = listOf(priorDay.openMs)
            assertEquals(wire.serverBars, broker.rangeDay(s, edge, priorDay)?.map { it.timeMs })
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun differentRangeSizesSessionBoundsAndRevisedAnchorsNeverJoin() = runTest {
        val s = RangeSeries("MESZ6", 4)
        val other = RangeSeries("MESZ6", 8)
        val wire = Wire().apply { stableRangeIds = true }
        val broker = ready(wire)
        try {
            broker.watchRangeCharts(setOf(s, other)); runCurrent()
            val edge = broker.rangeCharts.value.getValue(s).candles
            val count = wire.charts.size
            wire.serverBars = listOf(priorDay.openMs)
            val results = listOf(
                async { broker.rangeDay(s, edge, priorDay) },
                async { broker.rangeDay(other, edge, priorDay) },
                async { broker.rangeDay(s, edge, priorDay.copy(openMs = priorDay.openMs + 1_000L)) },
                async { broker.rangeDay(s, listOf(RangeCandle("id:revised", CACHE_NOW, 1, 1, 1, 1)), priorDay) }
            ).awaitAll()
            assertEquals(4, wire.charts.size - count)
            assertEquals(listOf(1, 1, 0, 1), results.map { it?.size })
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun closingRangeDuringSharedHistoryRejectsLatePackets() = runTest {
        val s = RangeSeries("MESZ6", 4)
        val wire = Wire().apply { stableRangeIds = true }
        val broker = ready(wire)
        try {
            broker.watchRangeCharts(setOf(s)); runCurrent()
            val edge = broker.rangeCharts.value.getValue(s).candles
            wire.automatic = false
            val reads = List(2) { async { broker.rangeDay(s, edge, priorDay) } }
            runCurrent()
            val id = wire.historicalId
            broker.watchRangeCharts(emptySet()); runCurrent()
            wire.page(id, listOf(priorDay.openMs), true); wire.eoh(id); runCurrent()
            assertTrue(reads.awaitAll().all { it == null })
            assertFalse(s in broker.rangeCharts.value)
            assertEquals(1, wire.cancelled.count { it == id.toString() })
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun retainedLayoutSeriesContinuesStreamingAndIsFinallyReleased() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        val a = "MESZ6" to Timeframe.M5
        val b = "MESZ6" to Timeframe.M1
        try {
            broker.watchQuotes(setOf(a.first))
            broker.watchAll(listOf(a, b)); runCurrent()
            val before = wire.charts.size
            val live = wire.liveSubscriptions.last().third
            repeat(200) { broker.watchAll(if (it % 2 == 0) listOf(a,b) else listOf(b,a)); runCurrent() }
            assertEquals(before, wire.charts.size)
            broker.watchAll(listOf(a)); runCurrent()
            advanceTimeBy(500)
            wire.bars(live, CACHE_NOW, "5501.00", "s"); runCurrent()
            broker.watchAll(listOf(a,b)); runCurrent()
            assertEquals(before, wire.charts.size)
            assertEquals(5501000000L, broker.history(b.first, b.second).last().close)
            broker.watchAll(listOf(a)); runCurrent()
            advanceTimeBy(651); runCurrent()
            assertTrue(live.toString() in wire.cancelled)
            broker.watchAll(emptyList()); runCurrent()
            assertTrue(wire.liveSubscriptions.all { it.third.toString() in wire.cancelled })
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun nativeRangeDayConfinesEveryWirePageAndKeepsLiveChart() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val wire = Wire().apply { stableRangeIds = true; serverBars = listOf(CACHE_NOW - 1_000L); pageLimit = 2_000 }
        val broker = ready(wire)
        broker.watchRangeCharts(setOf(series)); runCurrent()
        val recent = broker.rangeCharts.value.getValue(series).candles
        val open = Instant.parse("2026-12-28T23:00:00Z").toEpochMilliseconds()
        val close = Instant.parse("2026-12-29T22:00:00Z").toEpochMilliseconds()
        val data = List(4_100) { open + it * 1_000L }
        wire.serverBars = listOf(open - 1_000L) + data + close
        val count = wire.charts.size
        val result = broker.rangeDay(series, recent.take(2), com.unitrading.broker.CmeElectronicSession(open, close))
        assertEquals(data, result?.map { it.timeMs })
        val sent = wire.charts.drop(count)
        assertEquals(3, sent.size)
        for (body in sent) {
            val range = body.getValue("timeRange").jsonObject
            assertEquals(open, Instant.parse(range.str("asFarAsTimestamp")!!).toEpochMilliseconds())
            assertTrue(Instant.parse(range.str("closestTimestamp")!!).toEpochMilliseconds() in open until close)
        }
        assertEquals(recent, broker.rangeCharts.value.getValue(series).candles)
        broker.watchRangeCharts(emptySet()); runCurrent()
        assertNull(broker.rangeDay(series, recent.take(2), com.unitrading.broker.CmeElectronicSession(open, close)))
        assertEquals(3, wire.charts.size - count)
        broker.disconnect(); runCurrent()
    }

    @Test fun cachedTimeChartShowsRecentTwoThousandBeforeAnUnjoinedLongGap() = runTest {
        val anchor = CACHE_NOW - 3_200 * BAR_STEP
        val old = listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000))
        val store = Store()
        CandleCache(store, NAMESPACE, 6_000).write("MESZ6" to Timeframe.M5, old)
        val wire = Wire().apply {
            serverBars = (0..3_200).map { anchor + it * BAR_STEP }
            pageLimit = 2_000
            failBackfillAfter = 1
        }
        val broker = ready(wire, store, cacheBars = 5_000, capacity = 6_000)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val page = wire.charts.first { it.getValue("timeRange").jsonObject.str("asFarAsTimestamp") != null }
        assertEquals(Instant.fromEpochMilliseconds(CACHE_NOW - 2_000 * BAR_STEP).toString(),
            page.getValue("timeRange").jsonObject.str("asFarAsTimestamp"))
        val shown = broker.history("MESZ6", Timeframe.M5)
        assertEquals(CACHE_NOW, shown.last().timeMs)
        assertTrue(shown.all { it.timeMs > anchor }, "a disconnected old cache must not look joined")
        assertEquals(2_000, shown.count { it.timeMs > anchor })
        assertEquals(old, CandleCache(store, NAMESPACE, 6_000).read("MESZ6" to Timeframe.M5, CACHE_NOW))
        broker.disconnect(); runCurrent()
    }

    @Test fun automaticTimeHistoryStopsAtDesktopLimitWithoutSavingAnUnjoinedTail() = runTest {
        val anchor = CACHE_NOW - 3_200 * BAR_STEP
        val old = listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000))
        val store = Store()
        val cache = CandleCache(store, NAMESPACE, 6_000)
        cache.write("MESZ6" to Timeframe.M5, old)
        val wire = Wire().apply { serverBars = (0..3_200).map { anchor + it * BAR_STEP }; pageLimit = 2_000 }
        val broker = ready(wire, store, cacheBars = 2_000, capacity = 6_000, automaticLimit = 2_000)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val visible = broker.history("MESZ6", Timeframe.M5)
        assertTrue(visible.isNotEmpty() && visible.size <= 2_000)
        assertTrue(visible.all { it.timeMs > anchor })
        assertEquals(old, cache.read("MESZ6" to Timeframe.M5, CACHE_NOW))
        assertFalse(wire.charts.any { it.getValue("timeRange").jsonObject.str("asFarAsTimestamp") == Instant.fromEpochMilliseconds(anchor).toString() })
        broker.disconnect(); runCurrent()
    }

    @Test fun joinedRecentGapIsCachedBeforeOlderBackfillFinishes() = runTest {
        val anchor = CACHE_NOW - 100 * BAR_STEP
        val old = List(2_000) { i -> Candle(anchor - (1_999 - i) * BAR_STEP,
            5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5) }
        val store = Store()
        CandleCache(store, NAMESPACE, 3_000).write("MESZ6" to Timeframe.M5, old)
        val wire = Wire().apply {
            serverBars = (0..100).map { anchor + it * BAR_STEP }
            failBackfillAfter = 1
        }
        val broker = ready(wire, store, cacheBars = 3_000)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        val saved = CandleCache(store, NAMESPACE, 3_000).read("MESZ6" to Timeframe.M5, CACHE_NOW)
        assertEquals(old.first().timeMs, saved.first().timeMs)
        assertEquals(CACHE_NOW - BAR_STEP, saved.last().timeMs)
        assertTrue(saved.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == BAR_STEP })
        broker.disconnect(); runCurrent()
    }

    @Test fun cachedTimeChartTreatsAnEmptyEarlyCloseAsAnEmptyInterval() = runTest {
        val anchor = CACHE_NOW - 12 * 3_600_000L
        val old = listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000))
        val store = Store()
        CandleCache(store, NAMESPACE).write("MESZ6" to Timeframe.M5, old)
        val wire = Wire().apply { serverBars = emptyList() }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(old, broker.history("MESZ6", Timeframe.M5))
        assertEquals(old, CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW))
        assertFalse(broker.market.value.statusMessage.contains("未接上缓存"))
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeLoadsTheMissingIntervalAndJoinsAPagedCache() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val anchor = CACHE_NOW - 3_200_000
        fun key(at: Long) = "id:${chartSubscriptionKey(JsonPrimitive(at.toString()))}"
        val old = (2 downTo 0).map { n ->
            val at = anchor - n * 1_000L
            RangeCandle(key(at), at, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5)
        }
        val store = Store()
        val cache = RangeHistoryCache(store, "tradovate-demo-42", 6_000)
        cache.writeVerified(series, old, CACHE_NOW)
        val wire = Wire().apply { stableRangeIds = true; serverBars = (0..3_200).map { anchor + it * 1_000L } }
        val broker = ready(wire, store, cacheBars = 5_000, capacity = 6_000)
        broker.watchRangeCharts(setOf(series)); runCurrent()
        val requests = wire.charts.filter { it.getValue("chartDescription").jsonObject.str("elementSizeUnit") == "Range" }
        assertTrue(requests.size >= 2)
        assertEquals(Instant.fromEpochMilliseconds(anchor).toString(), requests.first().getValue("timeRange").jsonObject.str("asFarAsTimestamp"))
        val shown = broker.rangeCharts.value.getValue(series).candles
        assertEquals(old.first().key, shown.first().key)
        assertEquals(key(CACHE_NOW), shown.last().key)
        assertEquals(shown.size, shown.map { it.key }.distinct().size)
        val saved = cache.read(series, CACHE_NOW)
        assertEquals(old.first().key, saved.first().key)
        assertEquals(key(CACHE_NOW - 1_000), saved.last().key)
        broker.disconnect(); runCurrent()
    }

    @Test fun rangeAutomaticLimitKeepsOldCacheUntilUserRequestsOlderPage() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val anchor = CACHE_NOW - 3_200_000
        val key = "id:${chartSubscriptionKey(JsonPrimitive(anchor.toString()))}"
        val old = listOf(RangeCandle(key, anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5))
        val store = Store()
        val cache = RangeHistoryCache(store, "tradovate-demo-42", 6_000)
        cache.writeVerified(series, old, CACHE_NOW)
        val wire = Wire().apply { stableRangeIds = true; serverBars = (0..3_200).map { anchor + it * 1_000L }; pageLimit = 2_000 }
        val broker = ready(wire, store, cacheBars = 2_000, capacity = 6_000, automaticLimit = 2_000)
        broker.watchRangeCharts(setOf(series)); runCurrent()
        val visible = broker.rangeCharts.value.getValue(series).candles
        assertTrue(visible.size <= 2_000)
        assertTrue(visible.none { it.key == key })
        assertEquals(old, cache.read(series, CACHE_NOW))
        val count = wire.charts.size
        val older = broker.olderRange(series, visible.take(2))
        assertEquals(count + 1, wire.charts.size)
        assertEquals(key, older.first().key)
        assertEquals(old, cache.read(series, CACHE_NOW))
        broker.disconnect(); runCurrent()
    }

    @Test fun rangeBackfillFailureKeepsTheOldCheckpointAndDoesNotShowAFalseJoin() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val anchor = CACHE_NOW - 3_200_000
        val key = "id:${chartSubscriptionKey(JsonPrimitive(anchor.toString()))}"
        val old = listOf(RangeCandle(key, anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5))
        val store = Store()
        val cache = RangeHistoryCache(store, "tradovate-demo-42", 6_000)
        cache.writeVerified(series, old, CACHE_NOW)
        val wire = Wire().apply {
            stableRangeIds = true
            serverBars = (0..3_200).map { anchor + it * 1_000L }
            failBackfillAfter = 1
        }
        val broker = ready(wire, store, cacheBars = 5_000, capacity = 6_000)
        broker.watchRangeCharts(setOf(series)); runCurrent()
        val visible = broker.rangeCharts.value.getValue(series).candles
        assertEquals(2_000, visible.size)
        assertTrue(visible.none { it.key == key })
        assertEquals(old, cache.read(series, CACHE_NOW))
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeReusesTimestampKeysWhenTheTimesAreUnique() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val store = Store()
        val cache = RangeHistoryCache(store, "tradovate-demo-42", 2_500)
        val firstWire = Wire().apply { serverBars = (10..30).map { CACHE_NOW - it * 1_000L } }
        val first = ready(firstWire, store)
        first.watchRangeCharts(setOf(series)); runCurrent()
        val old = cache.read(series, CACHE_NOW)
        assertTrue(old.size >= 2 && old.all { it.key.startsWith("time:") })
        first.disconnect(); runCurrent()
        val nextWire = Wire().apply { serverBars = (1..30).map { CACHE_NOW - it * 1_000L } }
        val second = ready(nextWire, store)
        second.watchRangeCharts(setOf(series)); runCurrent()
        val request = nextWire.charts.first { it.getValue("chartDescription").jsonObject.str("elementSizeUnit") == "Range" }
        assertEquals(Instant.fromEpochMilliseconds(old[old.lastIndex - 1].timeMs).toString(),
            request.getValue("timeRange").jsonObject.str("asFarAsTimestamp"))
        val saved = cache.read(series, CACHE_NOW)
        assertTrue(saved.size > old.size)
        assertTrue(saved.zipWithNext().all { (a, b) -> a.timeMs < b.timeMs })
        second.disconnect(); runCurrent()
    }

    @Test fun activeRangePeriodicallyVerifiesClosedBarsWithoutPollingAClosedMarket() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val store = Store()
        val cache = RangeHistoryCache(store, "tradovate-demo-42", 2_500)
        val wire = Wire().apply { stableRangeIds = true; serverBars = (10..30).map { CACHE_NOW - it * 1_000L } }
        val broker = ready(wire, store)
        broker.watchRangeCharts(setOf(series)); runCurrent()
        val old = cache.read(series, CACHE_NOW)
        val requests = wire.charts.size
        advanceTimeBy(300_001); runCurrent()
        assertEquals(requests, wire.charts.size)
        wire.serverBars = (1..30).map { CACHE_NOW - it * 1_000L }
        wire.bars(wire.liveId, CACHE_NOW - 1_000L, source = "s")
        runCurrent(); advanceTimeBy(300_001); runCurrent()
        assertTrue(cache.read(series, CACHE_NOW).size > old.size)
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeDoesNotCacheTimestampOnlyBarsWithTheSameTime() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val store = Store()
        val cache = RangeHistoryCache(store, "tradovate-demo-42", 2_500)
        val wire = Wire().apply { serverBars = listOf(CACHE_NOW - BAR_STEP, CACHE_NOW - BAR_STEP) }
        val broker = ready(wire, store)
        broker.watchRangeCharts(setOf(series)); runCurrent()
        assertEquals(2, broker.rangeCharts.value.getValue(series).candles.size)
        assertTrue(cache.read(series, CACHE_NOW).isEmpty())
        broker.disconnect(); runCurrent()
    }

    @Test fun closedMarketKeepsItsCachedRangeWithoutInventingBars() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val anchor = CACHE_NOW - 12 * 3_600_000L
        val old = listOf(RangeCandle("id:$anchor", anchor, 5_500_000_000, 5_502_000_000,
            5_499_000_000, 5_500_250_000, 5))
        val store = Store()
        val cache = RangeHistoryCache(store, "tradovate-demo-42", 2_500)
        cache.writeVerified(series, old, CACHE_NOW)
        val wire = Wire().apply { stableRangeIds = true; serverBars = emptyList() }
        val broker = ready(wire, store)
        broker.watchRangeCharts(setOf(series)); runCurrent()
        assertEquals(old, broker.rangeCharts.value.getValue(series).candles)
        assertEquals(old, cache.read(series, CACHE_NOW))
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeSubscriptionsSurviveTabFocusAndRemainIndependentOfTimeBars() = runTest {
        for (shared in listOf(false, true)) {
            val wire = Wire().apply {
                sameId = shared
                serverBars = listOf(CACHE_NOW - BAR_STEP, CACHE_NOW - BAR_STEP)
            }
            val broker = ready(wire)
            val mes4 = RangeSeries("MESZ6", 4)
            val mes8 = RangeSeries("MESZ6", 8)
            val mcl = RangeSeries("MCLF7", 12)
            broker.watch("MNQZ6", Timeframe.M5)
            runCurrent()
            broker.watchRangeCharts(linkedSetOf(mes4, mes8, mcl))
            runCurrent()
            val ids = listOf(mes4, mes8, mcl).associateWith { series ->
                wire.liveSubscriptions.single { it.first == series.symbol && it.second == series.ticks.toLong() }.third
            }
            val history = broker.rangeCharts.value.getValue(mes4)
            assertEquals(2, history.candles.size)
            assertEquals(2, history.candles.map { it.key }.distinct().size)
            assertEquals(1, history.candles.map { it.timeMs }.distinct().size)
            val before = wire.charts.count { it["chartDescription"]?.jsonObject?.str("elementSizeUnit") == "Range" }
            broker.watchRangeCharts(linkedSetOf(mcl, mes4, mes8))
            for ((i, series) in ids.keys.withIndex()) {
                wire.bars(ids.getValue(series), CACHE_NOW + i, "550${i}.00", source = "s")
            }
            runCurrent()
            assertEquals(before, wire.charts.count { it["chartDescription"]?.jsonObject?.str("elementSizeUnit") == "Range" })
            ids.keys.forEachIndexed { i, series ->
                val snapshot = broker.rangeCharts.value.getValue(series)
                assertEquals(1, snapshot.liveUpdates)
                assertEquals(5_500_000_000L + i * 1_000_000L, snapshot.candles.last().close)
            }
            broker.watchRangeCharts(setOf(mes4, mcl))
            runCurrent()
            assertTrue(ids.getValue(mes8).toString() in wire.cancelled)
            assertFalse(ids.getValue(mes4).toString() in wire.cancelled)
            assertFalse(mes8 in broker.rangeCharts.value)
            assertTrue(broker.history("MNQZ6", Timeframe.M5).isNotEmpty())
            broker.disconnect()
            runCurrent()
        }
    }

    @Test fun rangeHistoriesAreSerialWithoutHoldingUpTimeCharts() = runTest {
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire)
        val first = RangeSeries("MESZ6", 4)
        val second = RangeSeries("MESZ6", 8)
        broker.watchRangeCharts(linkedSetOf(first, second)); runCurrent()
        fun rangeRequests() = wire.charts.filter { it.getValue("chartDescription").jsonObject.str("elementSizeUnit") == "Range" }
        assertEquals(1, rangeRequests().size)
        val firstHistoryId = wire.historicalId
        broker.watch("MNQZ6", Timeframe.M5); runCurrent()
        assertTrue(wire.charts.any { it.getValue("chartDescription").jsonObject.str("elementSizeUnit") != "Range" },
            "a pending Range replay must not hold the time-chart lock")
        assertEquals(1, rangeRequests().size)
        wire.automatic = true
        wire.eoh(firstHistoryId); runCurrent()
        assertEquals(2, rangeRequests().size)
        assertTrue(broker.rangeCharts.value.getValue(second).subscribed)
        broker.disconnect(); runCurrent()
    }

    @Test fun closingAWaitingRangeChartReleasesTheNextHistory() = runTest {
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire)
        val first = RangeSeries("MESZ6", 4)
        val second = RangeSeries("MESZ6", 8)
        broker.watchRangeCharts(linkedSetOf(first, second)); runCurrent()
        assertEquals(1, wire.charts.size)
        val firstLiveId = wire.realtimeId
        wire.automatic = true
        broker.watchRangeCharts(setOf(second)); runCurrent()
        assertTrue(firstLiveId.toString() in wire.cancelled)
        assertEquals(2, wire.charts.size)
        assertFalse(first in broker.rangeCharts.value)
        assertTrue(broker.rangeCharts.value.getValue(second).subscribed)
        broker.disconnect(); runCurrent()
    }

    @Test fun threeBackgroundSymbolsContinueReceivingTheirOwnLiveBars() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        val series = listOf("MESZ6" to Timeframe.M5, "MNQZ6" to Timeframe.M1, "MCLF7" to Timeframe.M15)
        broker.watchAll(series); runCurrent()
        assertTrue(series.all { (symbol, frame) -> wire.liveSubscriptions.any { it.first == symbol && it.second == (frame.seconds / 60).toLong() } })
        // Focusing another tab must retain all three streams.
        broker.watchAll(listOf(series[1], series[0], series[2])); runCurrent()
        val ids = series.map { (symbol, frame) -> wire.liveSubscriptions.last { it.first == symbol && it.second == (frame.seconds / 60).toLong() }.third }
        wire.bars(ids[0], CACHE_NOW - BAR_STEP, "5500.50")
        wire.bars(ids[1], CACHE_NOW - BAR_STEP, "5501.00")
        wire.bars(ids[2], CACHE_NOW - BAR_STEP, "5501.50")
        runCurrent()
        assertEquals(5_500_500_000L, broker.history(series[0].first, series[0].second).last().close)
        assertEquals(5_501_000_000L, broker.history(series[1].first, series[1].second).last().close)
        assertEquals(5_501_500_000L, broker.history(series[2].first, series[2].second).last().close)
        broker.watchAll(listOf(series[1], series[0])); runCurrent()
        val closed = broker.history(series[2].first, series[2].second)
        wire.bars(ids[2], CACHE_NOW - BAR_STEP, "5501.75"); runCurrent()
        assertEquals(closed, broker.history(series[2].first, series[2].second))
    }

    @Test fun rapidlySwitchingTabsWithoutPineKeepsTheirHistoryRequestsAndSubscriptions() = runTest {
        verifyRapidTabSwitches(emptyList())
    }

    @Test fun rapidlySwitchingTabsKeepsTheirPineRequestedSeries() = runTest {
        verifyRapidTabSwitches(listOf("MESZ6" to Timeframe.M15))
    }

    private suspend fun TestScope.verifyRapidTabSwitches(pineSeries: List<Pair<String, Timeframe>>) {
        val wire = Wire()
        val broker = ready(wire)
        val five = "MESZ6" to Timeframe.M5
        val one = "MNQZ6" to Timeframe.M1
        val series = listOf(five, one) + pineSeries
        broker.watchAll(series); runCurrent()
        val requests = wire.charts.size
        val subscriptions = wire.liveSubscriptions.toList()
        val cancellations = wire.cancelled.size
        val history = series.map { (symbol, frame) -> broker.history(symbol, frame) }
        assertTrue(history.all { it.isNotEmpty() })
        repeat(12) { index ->
            val ordered = if (index % 2 == 0) listOf(one, five) + pineSeries else series
            broker.watchAll(ordered)
            runCurrent()
        }
        assertEquals(requests, wire.charts.size, "Changing focus requested new chart history")
        assertEquals(subscriptions, wire.liveSubscriptions)
        assertEquals(cancellations, wire.cancelled.size)
        assertEquals(history, series.map { (symbol, frame) -> broker.history(symbol, frame) })
        broker.disconnect(); runCurrent()
    }

    @Test fun switchesBackWithOnlyTheMissingTailAndRefreshesTheOpenBar() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(INITIAL_VISIBLE_BARS.toLong(), wire.charts.first().getValue("timeRange").jsonObject.long("asMuchAsElements"))
        broker.watch("MESZ6", Timeframe.M1); runCurrent()
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(Instant.fromEpochMilliseconds(CACHE_NOW - BAR_STEP).toString(), lastRange(wire).str("asFarAsTimestamp"))
        assertNull(lastRange(wire)["asMuchAsElements"])
        wire.bars(wire.liveId, CACHE_NOW - BAR_STEP, "5501"); runCurrent()
        wire.bars(wire.liveId, CACHE_NOW); runCurrent()
        assertEquals(2, broker.history("MESZ6", Timeframe.M5).size)
        assertEquals(5_501_000_000L, broker.history("MESZ6", Timeframe.M5).first().close)
    }

    @Test fun repeatedWatchKeepsTheActiveSubscription() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val requests = wire.charts.size
        val cancelled = wire.cancelled.toList()
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(requests, wire.charts.size)
        assertEquals(cancelled, wire.cancelled)
    }

    @Test fun restartShowsDiskCacheBeforeTheServerReplies() = runTest {
        val store = Store()
        val first = ready(Wire(), store)
        first.watch("MESZ6", Timeframe.M5); runCurrent()
        first.disconnect(); runCurrent()
        assertEquals(1, store.values.size)
        val wire = Wire().apply { automatic = false }
        val second = ready(wire, store)
        second.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(1, second.history("MESZ6", Timeframe.M5).size)
        assertNotNull(lastRange(wire).str("asFarAsTimestamp"))
    }

    @Test fun unfinishedHistoryAndRealtimeNeverAdvanceTheSavedCheckpoint() = runTest {
        val store = Store()
        val seed = Candle(CACHE_NOW - 2 * BAR_STEP, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000)
        CandleCache(store, NAMESPACE).write("MESZ6" to Timeframe.M5, listOf(seed))
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.bars(wire.liveId, CACHE_NOW)
        wire.bars(wire.historicalId, CACHE_NOW - BAR_STEP); runCurrent()
        broker.watch("MESZ6", Timeframe.M1); runCurrent()
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(Instant.fromEpochMilliseconds(seed.timeMs).toString(), lastRange(wire).str("asFarAsTimestamp"))
        broker.disconnect(); runCurrent()
        assertEquals(listOf(seed), CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW))
    }

    @Test fun sharedSubscriptionIdPersistsHistoryAndPrefersRealtimeOverLateHistory() = runTest {
        val store = Store()
        val wire = Wire().apply { sameId = true }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.bars(wire.liveId, CACHE_NOW - BAR_STEP, "5501", "")
        wire.bars(wire.liveId, CACHE_NOW - BAR_STEP, "5500.25", "db"); runCurrent()
        assertEquals(5_501_000_000L, broker.history("MESZ6", Timeframe.M5).single().close)
        broker.disconnect(); runCurrent()
        assertEquals(5_501_000_000L, CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW).single().close)
    }

    @Test fun switchingDuringARequestCancelsTheOldSubscriptionBeforeBindingTheNewOne() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wire = Wire().apply { replyGate = gate }
        val broker = ready(wire)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        broker.watch("MESZ6", Timeframe.M1); runCurrent()
        assertEquals(1, wire.charts.size)
        gate.complete(Unit); runCurrent()
        assertEquals(listOf(5L, 1L), wire.charts.map { it.getValue("chartDescription").jsonObject.long("elementSize") }.distinct())
        assertEquals(1, wire.charts.count { it.getValue("chartDescription").jsonObject.long("elementSize") == 5L })
        assertTrue(wire.cancelled.containsAll(listOf("100", "101")))
        wire.bars(100, CACHE_NOW); runCurrent()
        assertEquals(1, broker.history("MESZ6", Timeframe.M1).size)
    }

    @Test fun minuteUpdatesNeverEnterTheHourlyChartDuringOrAfterAnIntervalSwitch() = runTest {
        val symbol = "MESZ6"
        val one = symbol to Timeframe.M1
        val hour = symbol to Timeframe.H1
        val hourStart = CACHE_NOW / Timeframe.H1.millis * Timeframe.H1.millis - Timeframe.H1.millis
        val store = Store()
        val wire = Wire().apply { serverBars = listOf(hourStart) }
        val broker = ready(wire, store)
        broker.watchAll(listOf(one))
        runCurrent()
        val minuteLive = wire.liveId
        val minuteHistory = wire.liveHistoricalId

        broker.watchAll(listOf(hour, one))
        runCurrent()
        val hourlyLive = wire.liveId
        assertNotEquals(minuteLive, hourlyLive)
        assertEquals(60L, wire.charts.last().getValue("chartDescription").jsonObject.long("elementSize"))
        val hourlyBefore = broker.history(symbol, Timeframe.H1)
        assertEquals(listOf(hourStart), hourlyBefore.map(Candle::timeMs))
        val at21 = hourStart + 21 * Timeframe.M1.millis
        wire.bars(minuteLive, at21, "5500.75")
        runCurrent()
        assertEquals(at21, broker.history(symbol, Timeframe.M1).last().timeMs)
        assertEquals(hourlyBefore, broker.history(symbol, Timeframe.H1))

        broker.watchAll(listOf(hour))
        runCurrent()
        assertTrue(wire.cancelled.containsAll(listOf(minuteHistory.toString(), minuteLive.toString())))
        wire.bars(minuteHistory, at21 + Timeframe.M1.millis, "5501")
        wire.bars(minuteLive, at21 + 2 * Timeframe.M1.millis, "5501.5")
        val nextHour = hourStart + Timeframe.H1.millis
        wire.bars(hourlyLive, nextHour, "5502")
        runCurrent()
        val hourlyAfter = broker.history(symbol, Timeframe.H1)
        assertEquals(listOf(hourStart, nextHour), hourlyAfter.map(Candle::timeMs))
        assertEquals(5_502_000_000L, hourlyAfter.last().close)
        broker.disconnect()
        runCurrent()
        assertEquals(hourlyAfter, CandleCache(store, NAMESPACE).read(hour, CACHE_NOW))
    }

    @Test fun diskFailureDoesNotBreakStreamingOrInMemoryReuse() = runTest {
        val store = Store().apply { fail = true }
        val wire = Wire()
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        assertTrue(broker.market.value.connected)
        wire.bars(wire.liveId, CACHE_NOW); runCurrent()
        broker.watch("MESZ6", Timeframe.M1); runCurrent()
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(Instant.fromEpochMilliseconds(CACHE_NOW).toString(), lastRange(wire).str("asFarAsTimestamp"))
        store.fail = false
        broker.disconnect(); runCurrent()
        assertTrue(store.values.isNotEmpty())
    }

    @Test fun truncatedHistoryPaginatesUntilItJoinsAnAlreadyFullCache() = runTest {
        val anchor = CACHE_NOW - 10 * BAR_STEP
        val store = Store()
        val old = List(CHART_BARS) { i -> Candle(anchor - (CHART_BARS - 1 - i) * BAR_STEP, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000) }
        CandleCache(store, NAMESPACE).write("MESZ6" to Timeframe.M5, old)
        val wire = Wire().apply { serverBars = (0..10).map { anchor + it * BAR_STEP }; pageLimit = 3 }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(1L, wire.charts.first().getValue("timeRange").jsonObject.long("asMuchAsElements"))
        val pages = wire.charts.drop(1).map { it.getValue("timeRange").jsonObject }
        assertTrue(pages.size > 1)
        assertTrue(pages.all { it.str("asFarAsTimestamp") == Instant.fromEpochMilliseconds(anchor).toString() })
        assertTrue(pages.zipWithNext().all { (a, b) -> Instant.parse(a.str("closestTimestamp")!!) > Instant.parse(b.str("closestTimestamp")!!) })
        assertFalse(wire.liveId.toString() in wire.cancelled)
        broker.disconnect(); runCurrent()
        val saved = CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW)
        assertEquals(CHART_BARS, saved.size)
        assertEquals(CACHE_NOW, saved.last().timeMs)
        assertTrue(saved.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == BAR_STEP })
    }

    @Test fun priorTwoThousandBarCacheIsExtendedFromItsOldestBar() = runTest {
        val anchor = CACHE_NOW - 10 * BAR_STEP
        val store = Store()
        val old = List(LEGACY_CHART_BARS) { i -> Candle(anchor - (LEGACY_CHART_BARS - 1 - i) * BAR_STEP,
            5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000) }
        CandleCache(store, NAMESPACE, CHART_BARS).write("MESZ6" to Timeframe.M5, old)
        val wire = Wire().apply { serverBars = List(CHART_BARS + 500) { CACHE_NOW - it * BAR_STEP }; pageLimit = 700 }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val bars = broker.history("MESZ6", Timeframe.M5)
        assertEquals(CHART_BARS, bars.size)
        assertEquals(CACHE_NOW, bars.last().timeMs)
        assertTrue(bars.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == BAR_STEP })
        assertTrue(wire.charts.drop(1).any { range(it).str("closestTimestamp") == Instant.fromEpochMilliseconds(old.first().timeMs).toString() })
        assertFalse(wire.liveId.toString() in wire.cancelled)
        broker.disconnect(); runCurrent()
        assertEquals(CHART_BARS, CandleCache(store, NAMESPACE, CHART_BARS).read("MESZ6" to Timeframe.M5, CACHE_NOW).size)
    }

    @Test fun failedBackfillKeepsTheOldCheckpointAndTheSameChartCanRetry() = runTest {
        val anchor = CACHE_NOW - 10 * BAR_STEP
        val store = Store()
        val old = listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000))
        CandleCache(store, NAMESPACE).write("MESZ6" to Timeframe.M5, old)
        val wire = Wire().apply {
            serverBars = (0..10).map { anchor + it * BAR_STEP }
            pageLimit = 3; failBackfillAfter = 1
        }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        assertEquals(old, CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW))
        val attempts = wire.charts.size
        wire.failBackfillAfter = null
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertTrue(wire.charts.size > attempts)
        broker.disconnect(); runCurrent()
        assertEquals(CACHE_NOW, CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW).last().timeMs)
    }

    @Test fun delayedLiveSubscriptionSnapshotCannotOverwriteNewerRealtime() = runTest {
        val store = Store()
        val anchor = CACHE_NOW - BAR_STEP
        CandleCache(store, NAMESPACE).write("MESZ6" to Timeframe.M5,
            listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000)))
        val wire = Wire()
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.bars(wire.liveId, anchor, "5501")
        wire.bars(wire.liveId - 1, anchor, "5500.25"); runCurrent()
        assertEquals(5_501_000_000L, broker.history("MESZ6", Timeframe.M5).single().close)
    }

    /** A reopened chart would otherwise draw the live bar right after a last bar that can be hours old. */
    @Test fun cachedChartShowsLiveBarsOnlyOnceTheBarsItLacksAreRead() = runTest {
        val store = Store()
        val anchor = CACHE_NOW - 3 * BAR_STEP
        CandleCache(store, NAMESPACE).write("MESZ6" to Timeframe.M5, listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000)))
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, store)
        fun times() = broker.history("MESZ6", Timeframe.M5).map { (CACHE_NOW - it.timeMs) / BAR_STEP }
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.bars(wire.liveId, CACHE_NOW, "5501"); runCurrent()
        assertEquals(listOf(3L), times())
        wire.page(wire.historicalId, listOf(anchor, anchor + BAR_STEP, anchor + 2 * BAR_STEP)); runCurrent()
        assertEquals(listOf(3L), times())
        wire.eoh(); runCurrent()
        assertEquals(listOf(3L, 2L, 1L, 0L), times())
        assertEquals(5_501_000_000L, broker.history("MESZ6", Timeframe.M5).last().close)
        wire.bars(wire.liveId, CACHE_NOW, "5502"); runCurrent()
        assertEquals(5_502_000_000L, broker.history("MESZ6", Timeframe.M5).last().close)
    }

    @Test fun cachedChartShowsLiveWithoutPretendingTheGapIsJoined() = runTest {
        val store = Store()
        val anchor = CACHE_NOW - 3 * BAR_STEP
        CandleCache(store, NAMESPACE).write("MESZ6" to Timeframe.M5, listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000)))
        var time = CACHE_NOW
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, store) { time }
        fun times() = broker.history("MESZ6", Timeframe.M5).map { (CACHE_NOW - it.timeMs) / BAR_STEP }
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        time += CHART_JOIN_HOLD_MS - 1
        wire.bars(wire.liveId, CACHE_NOW, "5501"); runCurrent()
        assertEquals(listOf(3L), times())
        time += 1
        wire.bars(wire.liveId, CACHE_NOW, "5502"); runCurrent()
        assertEquals(listOf(0L), times())
        assertEquals(listOf(anchor), CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW).map { it.timeMs })
    }

    @Test fun switchingWhileCancellingStillCleansEveryOldIdAndRetriesFailures() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val gate = CompletableDeferred<Unit>()
        wire.cancelGate = gate
        wire.rejectedCancellations += "100"
        broker.watch("MESZ6", Timeframe.M1); runCurrent()
        broker.watch("MESZ6", Timeframe.M15); runCurrent()
        gate.complete(Unit); runCurrent()
        assertTrue("101" in wire.cancelled)
        assertTrue(wire.cancelled.count { it == "100" } >= 2)
        wire.rejectedCancellations.clear()
        broker.watch("MESZ6", Timeframe.H1); runCurrent()
        assertTrue(wire.cancelled.count { it == "100" } >= 3)
        assertEquals(60L, wire.charts.last().getValue("chartDescription").jsonObject.long("elementSize"))
    }

    @Test fun earlyPacketOverflowCannotBecomeAPersistedCheckpoint() = runTest {
        val store = Store()
        val wire = Wire().apply { automatic = false; earlyPackets = 257 }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.eoh(); runCurrent()
        broker.disconnect(); runCurrent()
        assertTrue(store.values.isEmpty())
    }

    @Test fun chartTimeoutClosesTheSocketToReleaseUnacknowledgedSubscriptions() = runTest {
        val wire = Wire().apply { dropChartAck = true }
        val broker = ready(wire)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        advanceTimeBy(15_001); runCurrent()
        assertTrue(wire.marketClosed)
        assertFalse(broker.market.value.tradingReady)
        broker.disconnect(); runCurrent()
    }

    @Test fun unresponsiveCancellationHasOneFiveSecondBudgetForAllIds() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val requests = wire.charts.size
        wire.dropCancelAck = true
        broker.watch("MESZ6", Timeframe.M1); runCurrent()
        advanceTimeBy(5_001); runCurrent()
        assertTrue(wire.marketClosed)
        assertEquals(requests, wire.charts.size)
        broker.disconnect(); runCurrent()
    }

    private fun range(chart: JsonObject) = chart.getValue("timeRange").jsonObject

    /** The real server answers about a month per request, however many bars are asked for. */
    @Test fun freshChartPagesBackToAFullChartAndKeepsItsLiveStream() = runTest {
        val store = Store()
        val wire = Wire().apply { serverBars = List(CHART_BARS + 500) { CACHE_NOW - it * BAR_STEP }; pageLimit = 700 }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(INITIAL_VISIBLE_BARS.toLong(), range(wire.charts.first()).long("asMuchAsElements"))
        val pages = wire.charts.drop(1).map(::range)
        assertEquals(4, pages.size)
        val floor = Instant.fromEpochMilliseconds(chartHistoryFloor(Timeframe.M5, CACHE_NOW)).toString()
        assertTrue(pages.all { it.str("asFarAsTimestamp") == floor && it["asMuchAsElements"] == null })
        assertTrue(pages.zipWithNext().all { (a, b) -> Instant.parse(a.str("closestTimestamp")!!) > Instant.parse(b.str("closestTimestamp")!!) })
        val bars = broker.history("MESZ6", Timeframe.M5)
        assertEquals(CHART_BARS, bars.size)
        assertEquals(CACHE_NOW, bars.last().timeMs)
        assertTrue(bars.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == BAR_STEP })
        assertFalse(wire.liveId.toString() in wire.cancelled)
        wire.bars(wire.liveId, CACHE_NOW, "5501"); runCurrent()
        assertEquals(5_501_000_000L, broker.history("MESZ6", Timeframe.M5).last().close)
        advanceTimeBy(1_001); runCurrent()
        assertEquals(CHART_BARS, CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW).size)
    }

    /** The server replays a page newest day first; showing each packet would draw the chart from right to left. */
    @Test fun replayedPagesReachTheChartWhole() = runTest {
        val wire = Wire().apply { automatic = false; sameId = true }
        val broker = ready(wire)
        fun times() = broker.history("MESZ6", Timeframe.M5).map { (CACHE_NOW - it.timeMs) / BAR_STEP }
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.bars(wire.historicalId, CACHE_NOW, source = "db")
        wire.bars(wire.historicalId, CACHE_NOW - BAR_STEP, source = "db"); runCurrent()
        assertEquals(emptyList(), times())
        wire.bars(wire.historicalId, CACHE_NOW, source = "s"); runCurrent()
        assertEquals(listOf(1L, 0L), times(), "the marker after the replay shows the page")
        wire.eoh(); runCurrent()
        wire.bars(wire.historicalId, CACHE_NOW - 2 * BAR_STEP, source = "db"); runCurrent()
        assertEquals(listOf(1L, 0L), times())
        wire.bars(wire.liveId, CACHE_NOW, "5501", ""); runCurrent()
        assertEquals(listOf(2L, 1L, 0L), times(), "a live update carries what has arrived")
        assertEquals(5_501_000_000L, broker.history("MESZ6", Timeframe.M5).last().close)
        wire.bars(wire.historicalId, CACHE_NOW - 3 * BAR_STEP, source = "db"); runCurrent()
        wire.eoh(); runCurrent()
        assertEquals(listOf(3L, 2L, 1L, 0L), times(), "the end of a page shows it")
    }

    @Test fun freshChartStopsWhereTheServerHistoryEnds() = runTest {
        val store = Store()
        val wire = Wire().apply { serverBars = List(300) { CACHE_NOW - it * BAR_STEP }; pageLimit = 100 }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(300, broker.history("MESZ6", Timeframe.M5).size)
        val requests = wire.charts.size
        advanceTimeBy(1_001); runCurrent()
        assertEquals(requests, wire.charts.size)
        assertEquals(300, CandleCache(store, NAMESPACE).read("MESZ6" to Timeframe.M5, CACHE_NOW).size)
    }

    @Test fun freshChartRequestsAreBoundedWithoutSavingATruncatedCache() = runTest {
        val store = Store()
        val wire = Wire().apply { serverBars = List(CHART_BARS) { CACHE_NOW - it * BAR_STEP }; pageLimit = 10 }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(MAX_FRESH_HISTORY_PAGES, wire.charts.size)
        assertEquals(wire.charts.size * 10 - (wire.charts.size - 1), broker.history("MESZ6", Timeframe.M5).size)
        advanceTimeBy(1_001); runCurrent()
        assertTrue(store.values.isEmpty())
    }

    /** A cached series only grows at its end, so a partial one would stay partial. */
    @Test fun freshChartThatFailsPartWayStaysOutOfTheCacheAndStartsOver() = runTest {
        val store = Store()
        val wire = Wire().apply { serverBars = List(CHART_BARS) { CACHE_NOW - it * BAR_STEP }; pageLimit = 700; failBackfillAfter = 1 }
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.M5).size > 700)
        assertTrue("更早的历史" in broker.market.value.statusMessage, broker.market.value.statusMessage)
        advanceTimeBy(1_001); runCurrent()
        assertTrue(store.values.isEmpty())
        wire.failBackfillAfter = null
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(CHART_BARS, broker.history("MESZ6", Timeframe.M5).size)
        assertTrue(wire.charts.count { range(it)["asMuchAsElements"] != null } == 2)
    }

    @Test fun switchingAwayStopsPagingTheOldChart() = runTest {
        val wire = Wire().apply { serverBars = List(CHART_BARS) { CACHE_NOW - it * BAR_STEP }; pageLimit = 700; automatic = false }
        val broker = ready(wire)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.bars(wire.historicalId, CACHE_NOW - BAR_STEP)
        broker.watch("MESZ6", Timeframe.M1); runCurrent()
        wire.eoh(); runCurrent()
        assertEquals(1, wire.charts.count { it.getValue("chartDescription").jsonObject.long("elementSize") == 5L })
    }

    /** Entries from before paging hold about a month of intraday bars and would never deepen. */
    @Test fun seriesCachedBeforePagingIsReadAgain() = runTest {
        val store = Store()
        CandleCache(store, "demo-42").write("MESZ6" to Timeframe.M5, listOf(Candle(CACHE_NOW - 2 * BAR_STEP, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000)))
        val wire = Wire()
        val broker = ready(wire, store)
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(INITIAL_VISIBLE_BARS.toLong(), range(wire.charts.first()).long("asMuchAsElements"))
    }
    private val pineKey = "MESZ6" to Timeframe.H1
    private val hour = Timeframe.H1.millis
    private val edge = CACHE_NOW - CACHE_NOW % hour

    private suspend fun pineStore(count: Int = 12, end: Long = edge): Store = Store().also { store ->
        CandleCache(store, NAMESPACE, 12).write(pineKey, List(count) {
            Candle(end - (count - it - 1) * hour, 5500000000L, 5502000000L, 5499000000L, 5500000000L, 3)
        })
    }

    @Test fun pineNativeReopenUsesTheExistingHandshakeAndPreservesBothIds() = runTest {
        val wire = Wire().apply { serverBars = listOf(edge) }
        val store = pineStore()
        val broker = ready(wire, store, cacheBars = 12)
        broker.watchWithPine(List(4) { pineKey }, emptySet(), setOf(pineKey))
        runCurrent()
        assertEquals(1, wire.charts.size)
        assertEquals(1L, lastRange(wire).long("asMuchAsElements"))
        val live = wire.liveId
        val historical = wire.liveHistoricalId
        assertEquals(5500250000L, broker.history("MESZ6", Timeframe.H1).last().close)
        repeat(10) { broker.watchWithPine(listOf(pineKey), emptySet(), setOf(pineKey)); runCurrent() }
        assertEquals(1, wire.charts.size)
        wire.bars(live, edge, "5501.50", "s")
        runCurrent()
        assertEquals(5501500000L, broker.history("MESZ6", Timeframe.H1).last().close)
        broker.watchAll(emptyList()); runCurrent()
        assertEquals(setOf(live.toString(), historical.toString()), wire.cancelled.toSet())
        broker.disconnect()
        runCurrent() // disconnect flushes dirty chart history in its own job
        assertEquals(5501500000L, CandleCache(store, NAMESPACE, 12).read(pineKey, CACHE_NOW).last().close)
    }

    @Test fun pineTailNeedsHistoricalEvidenceAndCannotOverwriteRealtime() = runTest {
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, pineStore(), cacheBars = 12)
        broker.watchWithPine(listOf(pineKey), emptySet(), setOf(pineKey)); runCurrent()
        wire.bars(wire.liveId, edge, "5501", "s")
        wire.bars(wire.liveHistoricalId, edge, "5500.25", "db")
        wire.eoh(wire.liveHistoricalId); runCurrent()
        advanceTimeBy(CHART_JOIN_HOLD_MS + 1)
        assertEquals(1, wire.charts.size)
        assertEquals(5501000000L, broker.history("MESZ6", Timeframe.H1).last().close)
        broker.disconnect()
    }

    @Test fun missingPineEohUsesOneOriginalGapAndDoesNotBlockAnotherChart() = runTest {
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, pineStore(), cacheBars = 12)
        broker.watchWithPine(listOf(pineKey), emptySet(), setOf(pineKey)); runCurrent()
        val first = wire.liveHistoricalId
        broker.watchWithPine(listOf(pineKey,"MESZ6" to Timeframe.M5), emptySet(), setOf(pineKey)); runCurrent()
        assertEquals(2, wire.charts.size)
        advanceTimeBy(CHART_JOIN_HOLD_MS + 1);runCurrent()
        assertEquals(3, wire.charts.size)
        assertEquals(Instant.fromEpochMilliseconds(edge).toString(), lastRange(wire).str("asFarAsTimestamp"))
        wire.bars(wire.historicalId, edge, "5501"); wire.eoh(); runCurrent()
        wire.bars(first, edge); wire.eoh(first); runCurrent()
        assertEquals(3, wire.charts.size)
        assertEquals(5501000000L, broker.history("MESZ6", Timeframe.H1).last().close)
        assertFalse(wire.marketClosed)
        broker.disconnect()
    }

    @Test fun staleShortMismatchedOrPrimaryCacheNeverSuppressesTheGap() = runTest {
        for (mode in listOf("stale","short","mismatch","primary","empty")) {
            val wire = Wire().apply { serverBars = when(mode) {
                "mismatch" -> listOf(edge-hour)
                "empty" -> emptyList()
                else -> listOf(edge-hour, edge)
            } }
            val broker = ready(wire, pineStore(if (mode == "short") 11 else 12,
                if (mode == "stale") edge-hour else edge), cacheBars = 12)
            broker.watchWithPine(listOf(pineKey), emptySet(), if(mode == "primary") emptySet() else setOf(pineKey))
            runCurrent()
            assertEquals(2, wire.charts.size, mode)
            assertNotNull(lastRange(wire).str("asFarAsTimestamp"))
            broker.disconnect()
        }
    }

    @Test fun removingAPendingPineSeriesCannotWakeItAfterTimeout() = runTest {
        val wire = Wire().apply { automatic = false }
        val broker = ready(wire, pineStore(), cacheBars = 12)
        broker.watchWithPine(listOf(pineKey), emptySet(), setOf(pineKey)); runCurrent()
        broker.watchAll(emptyList());runCurrent()
        advanceTimeBy(CHART_JOIN_HOLD_MS+1)
        assertEquals(1, wire.charts.size)
        assertEquals(2, wire.cancelled.distinct().size)
        broker.disconnect()
    }

    @Test fun nativePineHistorySharesInFlightAndPersistsOnlyConfirmedRanges() = runTest {
        val times = List(24) { edge - (30 - it)*hour }
        val store = Store()
        val wire = Wire().apply { serverBars = times; replyGate = CompletableDeferred() }
        val broker = ready(wire,store)
        val start = times.first()
        val end = times.last()+hour
        val large = async { broker.pineHistory("MESZ6",Timeframe.H1,start,end) }
        runCurrent()
        val peers = List(4) { async { broker.pineHistory("MESZ6",Timeframe.H1,start+hour,end-hour) } }
        runCurrent()
        large.cancel()
        wire.replyGate!!.complete(Unit)
        val results = peers.awaitAll()
        assertTrue(results.all { it.candles.map(Candle::timeMs)==times.drop(1).dropLast(1) })
        assertEquals(1,wire.charts.size)
        assertEquals(0,broker.pineHistory("MESZ6", Timeframe.H1,start,end).requestStatistics?.requests)
        broker.disconnect()
        val reopened = Wire().apply { serverBars=times }
        val second = ready(reopened,store)
        assertEquals(times,second.pineHistory("MESZ6",Timeframe.H1,start,end).candles.map(Candle::timeMs))
        assertTrue(reopened.charts.isEmpty())
        second.pineHistory("MESZ6",Timeframe.M15,start,end)
        assertTrue(reopened.charts.isNotEmpty())
        second.disconnect()
    }

    @Test fun nativePineHistoryOnlyFillsMissingInteriorAndLeavesFormingTailUnconfirmed() = runTest {
        val times=List(14) { edge - (13-it)*hour }
        val wire=Wire().apply{serverBars=times}
        val broker=ready(wire)
        suspend fun read(i:Int,j:Int)=broker.pineHistory("MESZ6",Timeframe.H1,times[i],times[j])
        read(0,4);read(7,11)
        val data=read(0,11)
        assertEquals(times.take(11),data.candles.map(Candle::timeMs))
        assertEquals(3,wire.charts.size)
        assertEquals(Instant.fromEpochMilliseconds(times[4]).toString(),lastRange(wire).str("asFarAsTimestamp"))
        assertEquals(Instant.fromEpochMilliseconds(times[7]-1).toString(),lastRange(wire).str("closestTimestamp"))
        assertEquals(0,read(0,11).requestStatistics?.requests)
        repeat(2) { broker.pineHistory("MESZ6",Timeframe.H1,times[11],CACHE_NOW) }
        assertEquals(5,wire.charts.size)
        val saved=broker.cachedHistory("MESZ6",Timeframe.H1)
        assertTrue(saved.candles.none { it.timeMs == edge })
        broker.disconnect()
    }

    @Test fun failedPineWriteAndUnconfirmedEmptyReadsDoNotCreateAHit() = runTest {
        val time=edge-4*hour
        val wire=Wire().apply{serverBars=emptyList()}
        val store=Store()
        val broker=ready(wire,store)
        suspend fun read()=broker.pineHistory("MESZ6",Timeframe.H1,time,time+hour)
        assertTrue(read().candles.isEmpty())
        wire.serverBars=listOf(time)
        store.fail=true
        assertEquals(time,read().candles.single().timeMs)
        store.fail=false
        assertEquals(time,read().candles.single().timeMs)
        assertEquals(0,read().requestStatistics?.requests)
        assertEquals(3,wire.charts.size)
        broker.disconnect()
    }

}
