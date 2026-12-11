package com.unitrading.tradovate

import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.HistoricalRangeStatus
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

private const val NOW = 1_798_589_000_000L
private const val NAMESPACE = "v2-demo-42"
private val M5 = Timeframe.M5
private val H1 = Timeframe.H1

/** The watch list's history is read whole in the background, so that a chart opens from the cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryPreloadTest {
    @Test fun clearingOneSymbolReloadsAllOpenPeriodsAndKeepsOtherSymbols() = runTest {
        val wire = Wire()
        val store = Store()
        val broker = ready(wire, store, target = 20)
        val five = "MESZ6" to M5
        val hour = "MESZ6" to H1
        val other = "MNQZ6" to M5
        broker.watchAll(listOf(five, hour, other)); runCurrent()
        assertTrue(broker.history(five.first, five.second).isNotEmpty())
        assertTrue(broker.history(hour.first, hour.second).isNotEmpty())
        val otherBefore = broker.history(other.first, other.second)
        assertTrue(otherBefore.isNotEmpty())
        store.values.keys.removeAll { "-4d45535a36-" in it }
        wire.stalled += five
        wire.stalled += hour
        broker.clearChartHistory(setOf("MESZ6")); runCurrent()
        assertTrue(broker.history(five.first, five.second).isEmpty())
        assertTrue(broker.history(hour.first, hour.second).isEmpty())
        assertEquals(otherBefore, broker.history(other.first, other.second))
        wire.stalled.clear()
        broker.clearChartHistory(setOf("MESZ6")); runCurrent()
        assertTrue(broker.history(five.first, five.second).isNotEmpty())
        assertTrue(broker.history(hour.first, hour.second).isNotEmpty())
        broker.disconnect(); runCurrent()
    }
    private class Store : CandleCacheStore {
        val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }

    /** Answers every series with [serverBars] bars ending at [NOW], at most [pageLimit] per request, like the real paging. */
    private class Wire : TradovateWire {
        val delegate = MockTradovateWire()
        class Chart(val symbol: String, val minutes: Long, val range: JsonObject, val historicalId: Int, val realtimeId: Int) {
            val firstPage get() = (range.long("asMuchAsElements") ?: 0L) > 1L
            val ids get() = listOf(historicalId.toString(), realtimeId.toString())
        }
        val charts = mutableListOf<Chart>()
        val cancelled = mutableListOf<String>()
        val markets = mutableListOf<MockTradovateWire.MockSocket>()
        var lastBar = NOW
        var latestBarByPeriod: ((Long) -> Long)? = null
        var historyClose: ((Long) -> String)? = null
        var serverBars = CHART_BARS + 500
        var pageLimit = 700
        var sameId = false
        var ignorePageEnd = false
        val refused = mutableSetOf<String>()
        var refusals = 0
        /** Series whose pages are acknowledged and then never arrive. */
        val stalled = mutableSetOf<Pair<String, Timeframe>>()
        var stallPage: ((Chart) -> Boolean)? = null
        /** Symbols whose chart requests get no acknowledgement at all. */
        val silent = mutableSetOf<String>()
        var unanswered = 0
        var rejectCancellations = false
        /** Holds contract searches, and with them the watch list's discovery of a symbol. */
        var searchGate: CompletableDeferred<Unit>? = null
        private var nextId = 100

        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
            if (path.startsWith("contract/suggest")) searchGate?.await()
            return delegate.request(hosts, token, method, path, body)
        }
        override suspend fun socket(url: String): TradovateWireSocket {
            // A reconnect opens new sockets, so every call gets its own.
            if (!url.contains("md")) return delegate.MockSocket(false)
            val socket = delegate.MockSocket(true).also { markets += it }
            return object : TradovateWireSocket by socket {
                override suspend fun send(text: String) {
                    val route = text.substringBefore('\n')
                    if (route != "md/getChart" && route != "md/cancelChart") { socket.send(text); return }
                    val requestId = text.split('\n')[1]
                    val body = Json.parseToJsonElement(text.substringAfter("\n\n")).jsonObject
                    if (route == "md/cancelChart") {
                        cancelled += body.getValue("subscriptionId").jsonPrimitive.content
                        socket.queue.send("""a[{"i":$requestId,"s":${if (rejectCancellations) 500 else 200},"d":{}}]""")
                        return
                    }
                    val symbol = body.str("symbol")!!
                    if (symbol in silent) { unanswered++; return }
                    val description = body.getValue("chartDescription").jsonObject
                    val minutes = description.long("elementSize")!! * if (description.str("underlyingType") == "DailyBar") 1440 else 1
                    val range = body.getValue("timeRange").jsonObject
                    if (symbol in refused) {
                        refusals++
                        socket.queue.send("""a[{"i":$requestId,"s":500,"d":{}}]""")
                        return
                    }
                    val historicalId = nextId++
                    val realtimeId = if (sameId) historicalId else nextId++
                    val chart = Chart(symbol, minutes, range, historicalId, realtimeId)
                    charts += chart
                    socket.queue.send("""a[{"i":$requestId,"s":200,"d":{"historicalId":$historicalId,"realtimeId":$realtimeId}}]""")
                    if (symbol to Timeframe.ofMinutes(minutes.toInt()) in stalled || stallPage?.invoke(chart) == true) return
                    val step = minutes * 60_000
                    val start = range.str("asFarAsTimestamp")?.let { Instant.parse(it).toEpochMilliseconds() } ?: 0
                    val end = if (ignorePageEnd) lastBar else range.str("closestTimestamp")?.let { Instant.parse(it).toEpochMilliseconds() } ?: NOW
                    val count = minOf(range.long("asMuchAsElements")?.toInt() ?: Int.MAX_VALUE, pageLimit)
                    val latest = latestBarByPeriod?.invoke(step) ?: lastBar
                    val times = List(serverBars) { latest - it * step }.filter { it in start..end }.sorted().takeLast(count)
                    if (times.isNotEmpty()) {
                        val bars = times.joinToString(",") { at ->
                            val close = historyClose?.invoke(at) ?: "5500.25"
                            """{"timestamp":"${Instant.fromEpochMilliseconds(at)}","open":5500,"high":5502,"low":5499,"close":$close,"upVolume":3,"downVolume":2}"""
                        }
                        socket.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$historicalId,"s":"db","bars":[$bars]}]}}]""")
                    }
                    socket.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$historicalId,"eoh":true}]}}]""")
                }
            }
        }
        suspend fun live(id: Int, time: Long, close: String) {
            markets.last().queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"s":"","bars":[{"timestamp":"${Instant.fromEpochMilliseconds(time)}","open":5500,"high":5502,"low":5499,"close":$close,"upVolume":3,"downVolume":2}]}]}}]""")
        }
        suspend fun endHistory(id: Int) {
            markets.last().queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"eoh":true}]}}]""")
        }
        fun of(timeframe: Timeframe, symbol: String = "MESZ6") = charts.filter { it.symbol == symbol && it.minutes == (timeframe.seconds / Timeframe.MINUTE).toLong() }
        override fun close() = delegate.close()
    }

    private suspend fun TestScope.ready(wire: Wire, store: Store = Store(), target: Int = CHART_BARS, limit: Int = target, now: () -> Long = { NOW }): TradovateBroker {
        val session = TradovateSession(TradovateEnvironment.DEMO, "synthetic-preload-test-token-123456", null, 42, "test", 4_102_444_800_000)
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]))
        return TradovateBroker(session, wire, scope, now = now, candleCacheStore = store, chartCacheBars = target, chartCacheCapacity = limit).also { it.connect() }
    }

    private fun assertWhole(bars: List<Candle>, timeframe: Timeframe) {
        assertEquals(CHART_BARS, bars.size)
        assertEquals(NOW, bars.last().timeMs)
        assertTrue(bars.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == timeframe.millis })
    }

    private fun assertClosedCache(bars: List<Candle>, timeframe: Timeframe) {
        assertEquals(CHART_BARS, bars.size)
        assertEquals(NOW - timeframe.millis, bars.last().timeMs)
        assertTrue(bars.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == timeframe.millis })
    }

    @Test fun backgroundDepthStaysAtMinimumAndExplicitHistoryCanGrowToCapacity() = runTest {
        val wire = Wire().apply { serverBars = 4500 }
        val store = Store()
        val broker = ready(wire, store, target = 3000, limit = 4000)
        broker.preloadHistory(listOf("MESZ6" to M5))
        runCurrent()
        advanceTimeBy(1100)
        runCurrent()
        val saved = broker.cachedHistory("MESZ6", M5)
        assertEquals(3000, saved.candles.size)
        val first = saved.candles.first().timeMs
        val older = List(500) { i -> saved.candles.first().copy(timeMs = first - (500 - i) * M5.millis) }
        broker.cacheHistory("MESZ6", M5, CandleHistorySpan(older.first().timeMs, first), older)
        assertEquals(3500, broker.cachedHistory("MESZ6", M5).candles.size)
        broker.preloadHistory(listOf("MESZ6" to M5))
        runCurrent()
        assertEquals(3500, broker.cachedHistory("MESZ6", M5).candles.size)
    }

    @Test fun replayRangePagesPastTheLiveCacheLimitWithoutChangingTheLiveChart() = runTest {
        val wire = Wire().apply { serverBars = 6_000; pageLimit = 300 }
        val broker = ready(wire)
        broker.watch("MESZ6", M5); runCurrent()
        val live = broker.history("MESZ6", M5)
        val start = NOW - 5_000 * Timeframe.M1.millis
        val end = NOW - 100 * Timeframe.M1.millis
        val loaded = async { broker.historicalRange("MESZ6", Timeframe.M1, start, end) }
        runCurrent()
        val bars = loaded.await().candles
        assertEquals(4_900, bars.size)
        assertEquals(start, bars.first().timeMs)
        assertEquals(end - Timeframe.M1.millis, bars.last().timeMs)
        assertTrue(wire.of(Timeframe.M1).size > 10)
        assertEquals(live, broker.history("MESZ6", M5))
        assertTrue(wire.of(Timeframe.M1).flatMap { it.ids }.all { it in wire.cancelled })
    }

    @Test fun datedMonthKeepsCompletedBarsWhenTheBrokerRepeatsTheSamePage() = runTest {
        val newest = Instant.parse("2026-12-09T18:00:00Z").toEpochMilliseconds()
        val wire = Wire().apply { lastBar = newest; pageLimit = 300; ignorePageEnd = true }
        val broker = ready(wire)
        val result = async { broker.historicalRange("MESZ6", Timeframe.M1, newest - 600 * Timeframe.M1.millis, newest + 1) }
        runCurrent()
        val partial = result.await()
        assertEquals(HistoricalRangeStatus.PARTIAL, partial.status)
        assertFalse(partial.cacheable)
        assertEquals(300, partial.candles.size)
        assertEquals(newest, partial.candles.last().timeMs)
        assertContains(assertNotNull(partial.warning), "MESZ6")
        assertEquals(2, wire.of(Timeframe.M1).size)
        assertTrue(wire.of(Timeframe.M1).flatMap { it.ids }.all { it in wire.cancelled })
    }

    @Test fun openingPrefetchedRegularChartShowsSavedPeriodWhileNetworkIsStalled() = runTest {
        val recent = Instant.parse("2026-12-29T17:00:00Z").toEpochMilliseconds()
        val wire = Wire().apply { lastBar = recent; pageLimit = 500 }
        val store = Store()
        val broker = ready(wire, store) { recent }
        val key = "MESZ6" to M5
        broker.preloadHistory(listOf(key))
        broker.watchRegularHistory(emptyList(), listOf(key))
        runCurrent()
        advanceTimeBy(1_100); runCurrent()
        val rth = CandleCache(store, "rth-chi0830-1515-v1-demo-42").read(key, recent)
        val eth = CandleCache(store, NAMESPACE).read(key, recent)
        assertTrue(rth.isNotEmpty())
        assertTrue(eth.size > rth.size)
        assertTrue(rth.last().timeMs < recent) // Current RTH candle is still forming.
        wire.stalled += "MESZ6" to Timeframe.M1
        broker.watchRegularHistory(listOf(key), emptyList())
        runCurrent()
        assertEquals(rth, broker.regularHistory.value[key])
        val shown = broker.history(key.first, key.second)
        assertEquals(eth.drop(1), shown.dropLast(1))
        assertEquals(recent, shown.last().timeMs, "a forming bar may be visible without entering the cache")
    }

    @Test fun clearingRegularChartsDropsAllSelectedPeriodsWhileOtherSymbolsStayVisible() = runTest {
        val recent = Instant.parse("2026-12-29T17:00:00Z").toEpochMilliseconds()
        val wire = Wire().apply { lastBar = recent; pageLimit = 500 }
        val store = Store()
        val broker = ready(wire, store, target = 3, now = { recent })
        val five = "MESZ6" to M5
        val hour = "MESZ6" to H1
        val other = "MNQZ6" to M5
        broker.watchRegularHistory(listOf(five, hour, other), emptyList())
        runCurrent(); advanceTimeBy(1_100); runCurrent()
        assertTrue(broker.regularHistory.value[five].orEmpty().isNotEmpty())
        assertTrue(broker.regularHistory.value[hour].orEmpty().isNotEmpty())
        val before = broker.regularHistory.value[other]
        assertTrue(before.orEmpty().isNotEmpty())
        store.values.keys.removeAll { "-4d45535a36-" in it }
        wire.stalled += "MESZ6" to Timeframe.M1
        broker.clearChartHistory(setOf("MESZ6")); runCurrent()
        assertTrue(broker.regularHistory.value[five].isNullOrEmpty())
        assertTrue(broker.regularHistory.value[hour].isNullOrEmpty())
        assertEquals(before, broker.regularHistory.value[other])
        broker.disconnect(); runCurrent()
    }

    @Test fun listedSeriesAreReadWholeAndCachedWithoutTouchingTheChart() = runTest {
        val wire = Wire()
        val store = Store()
        val broker = ready(wire, store)
        broker.watch("MESZ6", M5); runCurrent()
        val chart = wire.of(M5).single { it.firstPage }
        broker.preloadHistory(listOf("MESZ6" to M5, "MESZ6" to H1, "@MES" to Timeframe.ofMinutes(1440))); runCurrent()

        assertWhole(broker.history("MESZ6", H1), H1)
        assertWhole(broker.history("@MES", Timeframe.ofMinutes(1440)), Timeframe.ofMinutes(1440))
        // The requests are a fresh chart's: the latest bars first, then pages back from the oldest bar read.
        val pages = wire.of(H1)
        assertTrue(pages.size >= 4)
        assertTrue(pages.first().firstPage)
        assertTrue(pages.drop(1).all { it.range.str("asFarAsTimestamp") != null && it.range["asMuchAsElements"] == null })
        assertTrue(pages.drop(1).any { Instant.parse(it.range.str("closestTimestamp")!!).toEpochMilliseconds() < NOW - 1_000 * H1.millis },
            "after the recent portion, the reader continues into older history")
        // No background subscription outlives its page, and the chart keeps its own.
        val background = wire.charts.filter { it.minutes != 5L }
        assertTrue(background.flatMap { it.ids }.all { it in wire.cancelled })
        assertTrue(chart.ids.none { it in wire.cancelled })
        assertEquals(1, wire.of(M5).count { it.firstPage }, "the chart reads the series it shows")
        wire.live(chart.realtimeId, NOW, "5501"); runCurrent()
        assertEquals(5_501_000_000L, broker.history("MESZ6", M5).last().close)

        advanceTimeBy(1_001); runCurrent()
        assertClosedCache(CandleCache(store, NAMESPACE).read("MESZ6" to H1, NOW), H1)
        assertClosedCache(CandleCache(store, NAMESPACE).read("@MES" to Timeframe.ofMinutes(1440), NOW), Timeframe.ofMinutes(1440))
    }

    /** Each open chart keeps its own live subscription; closing or changing one leaves the others alone. */
    @Test fun severalChartsStayLiveAtOnceAndClosingOneEndsOnlyItsSubscription() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        broker.watchAll(listOf("MESZ6" to M5, "MESZ6" to H1)); runCurrent()
        val five = wire.of(M5).single { it.firstPage }
        val hour = wire.of(H1).single { it.firstPage }
        assertWhole(broker.history("MESZ6", M5), M5)
        assertWhole(broker.history("MESZ6", H1), H1)
        assertTrue((five.ids + hour.ids).none { it in wire.cancelled }, "both charts keep their live subscription")
        wire.live(hour.realtimeId, NOW, "5501.5"); runCurrent()
        assertEquals(5_501_500_000L, broker.history("MESZ6", H1).last().close)
        assertEquals(5_500_250_000L, broker.history("MESZ6", M5).last().close, "a live bar goes to its own series only")
        wire.live(five.realtimeId, NOW, "5501"); runCurrent()
        assertEquals(5_501_000_000L, broker.history("MESZ6", M5).last().close)

        // A background read never repeats a series a chart is showing.
        broker.preloadHistory(listOf("MESZ6" to M5, "MESZ6" to H1)); runCurrent()
        assertEquals(1, wire.of(H1).count { it.firstPage })

        // The second window changes its interval: its old chart ends, the first one is neither cancelled nor asked for again.
        val daily = Timeframe.D1
        broker.watchAll(listOf("MESZ6" to M5, "MESZ6" to daily)); runCurrent()
        assertTrue(wire.of(H1).flatMap { it.ids }.all { it in wire.cancelled })
        assertTrue(five.ids.none { it in wire.cancelled })
        assertEquals(1, wire.of(M5).count { it.firstPage })
        assertTrue(broker.history("MESZ6", daily).isNotEmpty())

        // The second window closes.
        broker.watchAll(listOf("MESZ6" to M5)); runCurrent()
        assertTrue(wire.of(daily).filter { it.realtimeId != it.historicalId || it.firstPage }.flatMap { it.ids }.all { it in wire.cancelled })
        assertTrue(five.ids.none { it in wire.cancelled })
        wire.live(five.realtimeId, NOW, "5499.5"); runCurrent()
        assertEquals(5_499_500_000L, broker.history("MESZ6", M5).last().close)
    }

    /** Focusing either tab reuses both subscriptions. Closing a tab ends its own subscription. */
    @Test fun switchingTheWorkingChartLeavesTheOtherChartsLive() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        broker.watchAll(listOf("MESZ6" to M5, "MESZ6" to H1)); runCurrent()
        val five = wire.of(M5).single { it.firstPage }
        val hour = wire.of(H1).single { it.firstPage }
        // Activating the hour chart keeps the existing chart IDs.
        broker.watchAll(listOf("MESZ6" to H1, "MESZ6" to M5)); runCurrent()
        assertTrue(five.ids.none { it in wire.cancelled })
        assertTrue(hour.ids.none { it in wire.cancelled })
        assertEquals(hour, wire.of(H1).single { it.firstPage })
        broker.watchAll(listOf("MESZ6" to H1)); runCurrent()
        assertTrue(five.ids.all { it in wire.cancelled })
        assertTrue(hour.ids.none { it in wire.cancelled })
        wire.live(hour.realtimeId, NOW, "5501.75"); runCurrent()
        assertEquals(5_501_750_000L, broker.history("MESZ6", H1).last().close)
    }

    @Test fun preloadedChartShowsItsBarsAtOnceAndFetchesOnlyTheBarsSince() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        broker.watch("MESZ6", M5); runCurrent()
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        val before = wire.charts.size
        wire.stalled += "MESZ6" to H1

        broker.watch("MESZ6", H1); runCurrent()
        assertWhole(broker.history("MESZ6", H1), H1)
        val opened = wire.charts.drop(before)
        assertEquals(listOf(1L, null), opened.map { it.range.long("asMuchAsElements") })
        assertEquals(Instant.fromEpochMilliseconds(NOW - H1.millis).toString(), opened.last().range.str("asFarAsTimestamp"))
    }

    @Test fun cachedSeriesComeFromTheDiskWithoutAServerRequest() = runTest {
        val store = Store()
        val saved = List(40) { Candle(NOW - (39 - it) * 3_600_000L, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000) }
        CandleCache(store, NAMESPACE).write("MESZ6" to H1, saved)
        val wire = Wire()
        val broker = ready(wire, store)
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        assertEquals(saved, broker.history("MESZ6", H1))
        assertTrue(wire.charts.isEmpty())
    }

    @Test fun staleBackgroundCacheIsExtendedButTheFormingBarIsNotCached() = runTest {
        val frame = Timeframe.ofMinutes(3)
        val anchor = NOW - 100 * frame.millis
        val old = List(5) { i -> Candle(anchor - (4 - i) * frame.millis, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000) }
        val store = Store()
        CandleCache(store, NAMESPACE).write("MESZ6" to frame, old)
        val wire = Wire()
        val broker = ready(wire, store)
        broker.preloadHistory(listOf("MESZ6" to frame)); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        val saved = CandleCache(store, NAMESPACE).read("MESZ6" to frame, NOW)
        assertEquals(old.first().timeMs, saved.first().timeMs)
        assertEquals(NOW - frame.millis, saved.last().timeMs)
        assertTrue(saved.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == frame.millis })
        assertEquals(Instant.fromEpochMilliseconds(anchor).toString(), wire.of(frame).first().range.str("asFarAsTimestamp"))
    }

    @Test fun recentCacheResumesOlderBackgroundHistoryAfterRestart() = runTest {
        val store = Store()
        val old = List(2_000) { i -> Candle(NOW - (2_000 - i) * H1.millis, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5) }
        CandleCache(store, NAMESPACE, 3_000).write("MESZ6" to H1, old)
        val wire = Wire().apply { serverBars = 4_500 }
        val broker = ready(wire, store, target = 3_000)
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        val saved = CandleCache(store, NAMESPACE, 3_000).read("MESZ6" to H1, NOW)
        assertEquals(3_000, saved.size)
        assertEquals(NOW - H1.millis, saved.last().timeMs)
        assertTrue(saved.first().timeMs < old.first().timeMs)
    }

    @Test fun oneBackgroundRequestLeavesTheOtherSlotForAnOpenedChart() = runTest {
        val m3 = Timeframe.ofMinutes(3)
        val m10 = Timeframe.ofMinutes(10)
        val wire = Wire().apply { stalled += "MESZ6" to m3; stalled += "MESZ6" to m10 }
        val broker = ready(wire)
        broker.preloadHistory(listOf("MESZ6" to m3, "MESZ6" to m10, "MESZ6" to H1)); runCurrent()
        assertEquals(1, wire.of(m3).size)
        assertEquals(0, wire.of(m10).size)
        assertTrue(wire.of(H1).isEmpty(), "one background slot is reserved")
        wire.stalled.remove("MESZ6" to m3)
        broker.watch("MESZ6", m3); runCurrent()
        assertTrue(wire.of(m3).first().ids.all { it in wire.cancelled })
        assertTrue(broker.history("MESZ6", m3).isNotEmpty())
    }

    @Test fun multipleTabsAndBackgroundShareTwoServerHistorySlotsAndFocusWinsTheQueue() = runTest {
        val one = "MESZ6" to Timeframe.M1
        val five = "MESZ6" to Timeframe.M5
        val hour = "MESZ6" to Timeframe.H1
        val wire = Wire().apply { stalled += listOf(one, five, hour, "MESZ6" to Timeframe.M15) }
        val broker = ready(wire)
        broker.watchAll(listOf(one, five, hour)); runCurrent()
        broker.preloadHistory(listOf("MESZ6" to Timeframe.M15)); runCurrent()
        assertEquals(2, wire.charts.size)
        assertTrue(wire.of(Timeframe.H1).isEmpty())
        assertTrue(wire.of(Timeframe.M15).isEmpty())
        broker.watchAll(listOf(hour, one, five)); runCurrent()
        assertEquals(2, wire.charts.size, "switching tabs cannot exceed the limit while old replies are pending")
        wire.endHistory(wire.of(Timeframe.M5).first().historicalId); runCurrent()
        assertEquals(1, wire.of(Timeframe.H1).size, "the selected tab is dispatched before background work")
        assertTrue(wire.of(Timeframe.M15).isEmpty())
        broker.disconnect(); runCurrent()
    }

    @Test fun allRecentTimeframesStartBeforeDeepBackgroundBackfill() = runTest {
        val frames = listOf(3, 5, 10).map(Timeframe::ofMinutes)
        val wire = Wire().apply { serverBars = 5_000 }
        wire.stallPage = { it.minutes in listOf(3L, 5L) && wire.charts.count { page -> page.minutes == it.minutes } >= 4 }
        val broker = ready(wire, target = 3_000)
        broker.preloadHistory(frames.map { "MESZ6" to it }); runCurrent()
        assertTrue(broker.history("MESZ6", frames[2]).size >= 2_000, "the third interval gets its recent bars before deep pages wait")
    }

    @Test fun aLargeBackgroundGapJoinsTheOldCacheBeforeSaving() = runTest {
        val frame = Timeframe.ofMinutes(3)
        val anchor = NOW - 3_200 * frame.millis
        val old = List(5) { i -> Candle(anchor - (4 - i) * frame.millis, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5) }
        val store = Store()
        CandleCache(store, NAMESPACE, 6_000).write("MESZ6" to frame, old)
        val wire = Wire().apply { serverBars = 5_000 }
        val broker = ready(wire, store, target = 2_500, limit = 6_000)
        broker.preloadHistory(listOf("MESZ6" to frame)); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        val saved = CandleCache(store, NAMESPACE, 6_000).read("MESZ6" to frame, NOW)
        assertEquals(old.first().timeMs, saved.first().timeMs)
        assertEquals(NOW - frame.millis, saved.last().timeMs)
        assertTrue(saved.size > 3_200)
        assertTrue(saved.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == frame.millis })
    }

    @Test fun interruptedBackgroundGapKeepsThePreviousCache() = runTest {
        val frame = Timeframe.ofMinutes(3)
        val anchor = NOW - 3_200 * frame.millis
        val old = listOf(Candle(anchor, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5))
        val store = Store()
        CandleCache(store, NAMESPACE, 6_000).write("MESZ6" to frame, old)
        val wire = Wire().apply { serverBars = 5_000 }
        wire.stallPage = { it.minutes == 3L && wire.of(frame).size >= 3 }
        val broker = ready(wire, store, target = 2_500, limit = 6_000)
        broker.preloadHistory(listOf("MESZ6" to frame)); runCurrent()
        assertTrue(wire.of(frame).size >= 3)
        assertEquals(old, CandleCache(store, NAMESPACE, 6_000).read("MESZ6" to frame, NOW))
    }

    @Test fun backgroundRefreshKeepsTheLastRealBarAfterAnEarlyClose() = runTest {
        val frame = Timeframe.ofMinutes(3)
        val old = listOf(Candle(NOW - 12 * 3_600_000L, 5_500_000_000, 5_502_000_000, 5_499_000_000, 5_500_250_000, 5))
        val store = Store()
        CandleCache(store, NAMESPACE).write("MESZ6" to frame, old)
        val wire = Wire().apply { serverBars = 0 }
        val broker = ready(wire, store)
        broker.preloadHistory(listOf("MESZ6" to frame)); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        assertEquals(old, CandleCache(store, NAMESPACE).read("MESZ6" to frame, NOW))
        val count = wire.of(frame).size
        advanceTimeBy(60_000); runCurrent()
        assertEquals(count, wire.of(frame).size, "an empty session is not polled continuously")
    }

    @Test fun shortServerHistoryIsCachedAsFarAsItGoes() = runTest {
        val wire = Wire().apply { serverBars = 300; pageLimit = 100 }
        val store = Store()
        val broker = ready(wire, store)
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        assertEquals(300, broker.history("MESZ6", H1).size)
        val requests = wire.charts.size
        advanceTimeBy(PRELOAD_IDLE_MS * 2 + 1); runCurrent()
        assertEquals(requests, wire.charts.size, "a cached series is not read again")
        assertEquals(299, CandleCache(store, NAMESPACE).read("MESZ6" to H1, NOW).size)
    }

    @Test fun sharedSubscriptionIdIsReadAndCancelledOnce() = runTest {
        val wire = Wire().apply { sameId = true }
        val broker = ready(wire)
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        assertWhole(broker.history("MESZ6", H1), H1)
        assertEquals(wire.charts.map { it.historicalId.toString() }, wire.cancelled)
    }

    @Test fun openingASeriesThatIsBeingReadLeavesItToTheChart() = runTest {
        val wire = Wire().apply { stalled += "MESZ6" to H1 }
        val broker = ready(wire)
        broker.watch("MESZ6", M5); runCurrent()
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        val background = wire.of(H1).single()
        assertTrue(background.ids.none { it in wire.cancelled })
        assertTrue(broker.history("MESZ6", H1).isEmpty())

        wire.stalled.clear()
        broker.watch("MESZ6", H1); runCurrent()
        assertTrue(background.ids.all { it in wire.cancelled })
        assertWhole(broker.history("MESZ6", H1), H1)
        assertEquals(2, wire.of(H1).count { it.firstPage })
        val live = wire.of(H1).last { it.firstPage }
        assertTrue(live.ids.none { it in wire.cancelled })
    }

    @Test fun chartLeftBeforeItsHistoryWasWholeIsReadInTheBackground() = runTest {
        val wire = Wire().apply { stalled += "MESZ6" to H1 }
        val store = Store()
        val broker = ready(wire, store)
        broker.preloadHistory(listOf("MESZ6" to H1, "MESZ6" to M5))
        broker.watch("MESZ6", H1); runCurrent()
        assertEquals(1, wire.of(H1).size, "only the chart asks for the series it shows")
        assertTrue(broker.history("MESZ6", H1).isEmpty())
        assertWhole(broker.history("MESZ6", M5), M5)

        wire.stalled.clear()
        broker.watch("MESZ6", M5); runCurrent()
        assertWhole(broker.history("MESZ6", H1), H1)
        advanceTimeBy(1_001); runCurrent()
        assertClosedCache(CandleCache(store, NAMESPACE).read("MESZ6" to H1, NOW), H1)
    }

    @Test fun refusedSeriesWaitsLongerEachTimeAndTheOthersAreStillRead() = runTest {
        var time = NOW
        val wire = Wire().apply { refused += "NOPE" }
        val broker = ready(wire, now = { time })
        val status = broker.market.value.statusMessage
        broker.preloadHistory(listOf("NOPE" to H1, "MESZ6" to H1)); runCurrent()
        assertEquals(1, wire.refusals)
        // A second bounded reader may already have started when the refusal arrives.
        assertEquals(status, broker.market.value.statusMessage, "background failures stay off the status line")

        time += PRELOAD_PAUSE_MS; advanceTimeBy(PRELOAD_PAUSE_MS + 1); runCurrent()
        assertEquals(CHART_BARS, broker.history("MESZ6", H1).size)
        assertEquals(1, wire.refusals)
        time += PRELOAD_RETRY_MS - PRELOAD_PAUSE_MS - 1; advanceTimeBy(PRELOAD_RETRY_MS); runCurrent()
        assertEquals(1, wire.refusals)
        time += 1; advanceTimeBy(PRELOAD_IDLE_MS + 1); runCurrent()
        assertEquals(2, wire.refusals)
        time += PRELOAD_RETRY_MS; advanceTimeBy(PRELOAD_RETRY_MS + 1); runCurrent()
        assertEquals(2, wire.refusals, "the second wait is twice the first")
    }

    @Test fun stalledPageIsGivenUpAndItsSubscriptionCancelled() = runTest {
        var time = NOW
        val wire = Wire().apply { stalled += "MESZ6" to H1 }
        val broker = ready(wire, now = { time })
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        val page = wire.of(H1).single()
        time += PRELOAD_PAGE_TIMEOUT_MS; advanceTimeBy(PRELOAD_PAGE_TIMEOUT_MS + 1); runCurrent()
        assertTrue(page.ids.all { it in wire.cancelled })
        assertTrue(broker.history("MESZ6", H1).isEmpty())
        assertTrue(broker.market.value.connected)

        wire.stalled.clear()
        time += PRELOAD_RETRY_MS; advanceTimeBy(PRELOAD_RETRY_MS + 1); runCurrent()
        assertEquals(CHART_BARS, broker.history("MESZ6", H1).size)
    }

    /** A subscription the server keeps takes one of its chart slots, which the chart and the leader checks need. */
    @Test fun unconfirmedCancellationPausesTheReaderInsteadOfOpeningMoreSubscriptions() = runTest {
        var time = NOW
        val wire = Wire().apply { rejectCancellations = true }
        val broker = ready(wire, now = { time })
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        val first = wire.charts.single()
        assertTrue(broker.history("MESZ6", H1).isEmpty())
        assertTrue(broker.market.value.connected)

        wire.rejectCancellations = false
        time += PRELOAD_RETRY_MS; advanceTimeBy(PRELOAD_RETRY_MS + 1); runCurrent()
        assertWhole(broker.history("MESZ6", H1), H1)
        assertTrue(first.ids.all { id -> wire.cancelled.count { it == id } == 2 }, "the next cleanup retries what stayed pending")
    }

    /** Only closing the socket releases a subscription whose identifiers never arrived; the quotes use that socket too. */
    @Test fun unansweredRequestReleasesTheConnectionOnceAndThenStaysAway() = runTest {
        var time = NOW
        val wire = Wire().apply { silent += "MESZ6" }
        val broker = ready(wire, now = { time })
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        time += 15_000; advanceTimeBy(15_001); runCurrent()
        assertFalse(broker.market.value.tradingReady)
        // The reconnect waits three seconds, and its REST calls are paced.
        time += 30_000; advanceTimeBy(30_000); runCurrent()
        assertEquals(2, wire.markets.size)
        assertTrue(broker.market.value.connected, broker.market.value.statusMessage)
        assertEquals(1, wire.unanswered)

        time += PRELOAD_RESET_PAUSE_MS - 31_000; advanceTimeBy(PRELOAD_RESET_PAUSE_MS - 31_000); runCurrent()
        assertEquals(1, wire.unanswered)
        assertEquals(2, wire.markets.size)
        wire.silent.clear()
        time += 1_000; advanceTimeBy(PRELOAD_IDLE_MS + 1); runCurrent()
        assertWhole(broker.history("MESZ6", H1), H1)
    }

    /** Leader checks share the server's chart budget and gate orders. */
    @Test fun watchListChecksGoFirst() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wire = Wire().apply { searchGate = gate }
        val broker = ready(wire)
        broker.watchQuotes(setOf("ZZZ")); runCurrent()
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        assertTrue(wire.charts.isEmpty())
        gate.complete(Unit)
        advanceTimeBy(1_000); runCurrent()
        assertWhole(broker.history("MESZ6", H1), H1)
    }

    @Test fun readerStartsAgainOnTheNewConnectionAfterAReconnect() = runTest {
        val wire = Wire().apply { stalled += "MESZ6" to H1 }
        val broker = ready(wire)
        broker.preloadHistory(listOf("MESZ6" to H1)); runCurrent()
        assertEquals(1, wire.of(H1).size)

        wire.stalled.clear()
        wire.markets.single().queue.close()
        // The reconnect waits three seconds, and its REST calls are paced.
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, wire.markets.size)
        assertTrue(broker.market.value.connected, broker.market.value.statusMessage)
        assertWhole(broker.history("MESZ6", H1), H1)
    }

    /** Drives the actual adapter with historical pages and live updates across a market-socket reconnect. */
    suspend fun capturePineReconnect(scope: TestScope, symbol: String, anchor: Long,
        capture: (String, BrokerPlugin, Long) -> Unit) = with(scope) {
        var missedTime = 0L
        val clock = { anchor + 20_000L + testScheduler.currentTime + missedTime }
        val wire = Wire().apply {
            serverBars = 180
            latestBarByPeriod = { step -> clock() / step * step - step }
            historyClose = { time -> if (time in anchor until anchor + M5.millis) "5501.50" else "5500.25" }
        }
        val broker = ready(wire, target = 120, now = clock)
        try {
            broker.watchAll(listOf(symbol to Timeframe.M1, symbol to M5))
            advanceTimeBy(2_100); runCurrent()
            capture("before", broker, clock())
            val disconnected = wire.markets.single()
            val beforeReconnect = wire.charts.size
            disconnected.queue.close(); runCurrent()
            assertFalse(broker.market.value.tradingReady, "Losing the market socket must disable trading")
            missedTime = 7 * Timeframe.M1.millis
            advanceTimeBy(15_000); runCurrent()
            assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
            assertNotSame(disconnected, wire.markets.last())
            capture("recovered", broker, clock())

            suspend fun publishTrade(close: String) {
                for (frame in listOf(Timeframe.M1, M5)) {
                    val stream = wire.charts.drop(beforeReconnect).last { chart ->
                        chart.symbol == symbol && chart.minutes * 60_000L == frame.millis &&
                            chart.realtimeId.toString() !in wire.cancelled
                    }
                    wire.live(stream.realtimeId, clock() / frame.millis * frame.millis, close)
                }
                runCurrent()
            }
            publishTrade("5500.50")
            capture("first tick", broker, clock())
            advanceTimeBy(1_000)
            publishTrade("5501.75")
            capture("second tick", broker, clock())
        } finally {
            broker.disconnect(); runCurrent()
        }
    }

    @Test fun emptyListStopsTheReader() = runTest {
        val wire = Wire().apply { refused += "NOPE" }
        var time = NOW
        val broker = ready(wire, now = { time })
        broker.preloadHistory(listOf("NOPE" to H1, "MESZ6" to H1)); runCurrent()
        val alreadyStarted = wire.charts.size
        broker.preloadHistory(emptyList())
        time += PRELOAD_RETRY_MS; advanceTimeBy(PRELOAD_RETRY_MS + 1); runCurrent()
        assertEquals(1, wire.refusals)
        assertEquals(alreadyStarted, wire.charts.size, "clearing targets schedules no new reads")
    }
}
