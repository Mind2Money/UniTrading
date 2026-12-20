package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

private const val END = 1798500000000L
private const val MINUTE = 60_000L

@OptIn(ExperimentalCoroutinesApi::class)
private class ChartFixture(val test: TestScope, val base: MockTradovateWire = MockTradovateWire()) : TradovateWire by base {
    val sent = mutableListOf<Pair<Long, JsonObject>>()
    var cancelled = 0
    var penalty: (Int, JsonObject) -> String? = { _, _ -> null }
    var rejectOneCancel = false
    var omitAck = false
    var omitEnd = false
    var passLive = false
    var rows: (Int, List<Long>) -> List<Long> = { _, times -> times }
    var extra = ""
    val disk = mutableMapOf<String, String>()
    private val store = object : CandleCacheStore {
        override suspend fun read(key: String) = disk[key]
        override suspend fun write(key: String, value: String) { disk[key] = value }
    }
    val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-chart-user", null, 42, "test", 4102444800000),
        this, CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext.job)),
        now = { END + 86_400_000L + test.currentTime }, candleCacheStore = store,
        budgets = TradovateRequestBudgets(test.testScheduler.timeSource))
    override suspend fun socket(url: String): TradovateWireSocket {
        val socket = base.socket(url)
        if (!url.contains("md")) return socket
        return object : TradovateWireSocket by socket {
            override suspend fun send(text: String) {
                val path = text.substringBefore('\n')
                if (path == "md/cancelChart") {
                    cancelled++
                    if (rejectOneCancel) {
                        rejectOneCancel = false
                        val id = text.split('\n')[1]
                        base.market.queue.send("""a[{"i":$id,"s":400,"d":{"errorText":"mock reject"}}]""")
                        return
                    }
                }
                if (path != "md/getChart") return socket.send(text)
                val body = Json.parseToJsonElement(text.substringAfter("\n\n")).jsonObject
                if (passLive && "asMuchAsElements" in body.getValue("timeRange").jsonObject) return socket.send(text)
                val id = text.split('\n')[1]
                sent += test.currentTime to body
                val n = sent.size
                if (omitAck) return
                val hold = penalty(n, body)
                test.backgroundScope.launch {
                    delay(20)
                    suspend fun push(frame: String) = base.market.queue.send("a[$frame]")
                    if (hold != null) {
                        push("""{"i":$id,"s":200,"d":$hold}""")
                        return@launch
                    }
                    val sub = n + 900
                    push("""{"i":$id,"s":200,"d":{"historicalId":$sub,"realtimeId":$sub}}""")
                    if (omitEnd) return@launch
                    val range = body.getValue("timeRange").jsonObject
                    val start = Instant.parse(range.str("asFarAsTimestamp")!!).toEpochMilliseconds()
                    val end = Instant.parse(range.str("closestTimestamp")!!).toEpochMilliseconds()
                    val bars = rows(n, (start..end step MINUTE).toList()).joinToString(",") { time ->
                        """{"timestamp":"${Instant.fromEpochMilliseconds(time)}","open":5500,"high":5501,"low":5499,"close":5500,"upVolume":3,"downVolume":2}"""
                    }
                    push("""{"e":"chart","d":{"charts":[{"id":$sub,"s":"db","bars":[$bars$extra]},{"id":$sub,"eoh":true}]}}""")
                }
            }
        }
    }
    suspend fun read(offset: Int = 0, symbol: String = "MESZ6", source: ApiSource = ApiSource.USER): HistoricalRangeResult {
        val end = END - offset * 10 * MINUTE
        val result = broker.historyFrom(symbol, Timeframe.M1, end - 10 * MINUTE, end, source)
        assertTrue(result.cacheable)
        assertEquals((10 downTo 1).map { end - it * MINUTE }, result.candles.map { it.timeMs })
        return result
    }
    val retries get() = sent.count { it.second.ticket() != null }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChartReadTest {
    private suspend fun TestScope.scenario(label: String, block: suspend ChartFixture.() -> Unit) {
        val f = ChartFixture(this)
        try {
            f.broker.connect()
            val start = currentTime
            f.block()
            println("RANGE|$label|${f.sent.size}|${f.retries}|${f.cancelled}|${currentTime-start}|${f.sent.map { it.first-start }}")
        } finally { f.broker.disconnect(); runCurrent() }
    }

    @Test fun ticketAndNextPage() = runTest {
        for (wait in listOf(750, 1000, 3000, 12000)) scenario("ticket$wait") {
            penalty = { n,_ -> if (n == 1) """{"p-ticket":"test","p-time":${wait/1000.0}}""" else null }
            read()
            read(1)
            assertEquals(1, retries)
            assertEquals(sent.first().second, JsonObject(sent[1].second - "p-ticket"))
            assertEquals("test", sent[1].second.ticket())
            assertEquals(listOf(0L, 20L + wait, 40L + wait), sent.map { it.first - sent.first().first })
            assertEquals(2, cancelled)
            assertTrue(broker.apiBudget.permits(BudgetWork.PRELOAD))
        }
    }

    @Test fun sameAndDifferentWindows() = runTest {
        scenario("duplicate") {
            coroutineScope { List(10) { async { read() } }.awaitAll() }
            assertEquals(1, sent.size)
            assertEquals(1, cancelled)
        }
        scenario("multiple") {
            coroutineScope { List(4) { async { read(it) } }.awaitAll() }
            assertEquals(listOf(0L, 0L, 20L, 20L), sent.map { it.first - sent.first().first })
            assertEquals(4, cancelled)
        }
        scenario("scroll") {
            repeat(6) { read(it) }
            assertEquals(6, sent.size)
            assertEquals(6, cancelled)
        }
        scenario("cache") {
            val candles = read().candles
            broker.cacheHistory("MESZ6", Timeframe.M1, CandleHistorySpan(END-10*MINUTE, END), candles)
            val hit = read()
            assertEquals(candles, hit.candles)
            assertEquals(0, hit.requestStatistics?.requests)
            assertEquals(1, sent.size)
        }
    }

    @Test fun longestDeadlineWinsAndNoLocalTailIsAdded() = runTest {
        scenario("overlap") {
            penalty = { n, _ -> if (n == 1) """{"p-ticket":"first","p-time":0.75}""" else null }
            val task = async { read() }
            advanceTimeBy(500)
            broker.apiBudget.observe(null, "md/getChart", 200, penaltyMs = 3000)
            advanceTimeBy(100)
            broker.apiBudget.observe(null, "md/getChart", 200, penaltyMs = 100)
            advanceTimeBy(2900)
            assertEquals(1, sent.size)
            task.await()
            assertEquals(3500L, sent.last().first - sent.first().first)
            assertEquals("first", sent.last().second.ticket())
        }
    }

    @Test fun refusedRetryStopsEvenWhenServerIssuesNewTickets() = runTest {
        scenario("repeated") {
            penalty = { n, _ -> """{"p-ticket":"p$n","p-time":0.75}""" }
            assertFailsWith<TradovateRemoteException> { read() }
            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(2, sent.size)
            assertEquals(1, retries)
            assertEquals(0, cancelled)
        }
    }

    @Test fun challengesAndMissingTimingNeverReplay() = runTest {
        for (body in listOf("""{"p-ticket":"mock","p-time":1,"p-captcha":true}""",
            """{"p-ticket":"mock"}""", """{"p-ticket":"mock","p-time":-3}""",
            """{"p-time":3}""")) scenario("unsafe") {
            penalty = { _, _ -> body }
            assertFailsWith<TradovateRemoteException> { read() }
            assertFailsWith<TradovateRemoteException> { read(1) }
            assertEquals(1, sent.size)
            assertEquals(0, retries)
        }
    }

    @Test fun cancelOneCallerThenCancelTheLastQueuedCaller() = runTest {
        scenario("cancel") {
            val first = async { read() }
            val keep = async { read() }
            val other = async { read(1) }
            runCurrent()
            assertEquals(2, sent.size)
            val obsolete = async { read(2) }
            val obsoleteToo = async { read(2) }
            runCurrent()
            first.cancelAndJoin()
            obsolete.cancelAndJoin()
            obsoleteToo.cancelAndJoin()
            keep.await()
            other.await()
            runCurrent()
            assertEquals(2, sent.size)
            assertEquals(2, cancelled)
        }
    }

    @Test fun lastCallerLeavesDuringServerWait() = runTest {
        scenario("abandon") {
            penalty = { _, _ -> """{"p-ticket":"mock","p-time":12}""" }
            val task = launch { read() }
            advanceTimeBy(200)
            task.cancelAndJoin()
            advanceTimeBy(15_000)
            runCurrent()
            assertEquals(1, sent.size)
            assertEquals(0, retries)
        }
    }

    @Test fun partiallyCoveredRangesAndOtherSymbolsStillLoad() = runTest {
        scenario("hole") {
            val bars = read().candles
            broker.cacheHistory("MESZ6", Timeframe.M1, CandleHistorySpan(END-10*MINUTE, END-6*MINUTE), bars.take(4))
            broker.cacheHistory("MESZ6", Timeframe.M1, CandleHistorySpan(END-5*MINUTE, END), bars.takeLast(5))
            assertEquals(bars, read().candles)
            read(symbol = "NQZ6")
            assertEquals(3, sent.size)
        }
    }

    @Test fun promotedReadRemainsManualWhenPreloadBudgetCloses() = runTest {
        scenario("promoteAtThreshold") {
            val active = async { read(0, source = ApiSource.PRELOAD) }
            val visible = async { read(1) }
            runCurrent()
            val pending = async { read(2, source = ApiSource.PRELOAD) }
            runCurrent()
            assertEquals(2, sent.size)
            repeat(4000) { broker.apiBudget.dispatch(false) }
            assertFalse(broker.apiBudget.permits(BudgetWork.PRELOAD))
            val manual = async { read(2) }
            awaitAll(active, visible, pending, manual)
            assertEquals(3, sent.size)
            assertEquals(3, cancelled)
        }
    }

    @Test fun manualScrollPromotesQueuedBackgroundRead() = runTest {
        scenario("priority") {
            val active = async { read(0, source = ApiSource.PRELOAD) }
            val visible = async { read(1) }
            runCurrent()
            val cold = async { read(2, source = ApiSource.PRELOAD) }
            val promoted = async { read(3, source = ApiSource.PRELOAD) }
            runCurrent()
            val manual = async { read(3) }
            awaitAll(active, visible, cold, promoted, manual)
            assertEquals(4, sent.size)
            val order = sent.map { (_, body) ->
                val t = body.getValue("timeRange").jsonObject.str("asFarAsTimestamp")!!
                (END - Instant.parse(t).toEpochMilliseconds()) / (10*MINUTE) - 1
            }
            assertTrue(order.indexOf(3L) < order.indexOf(2L), order.toString())
        }
    }

    @Test fun eohDeadlineRetiresOnlyTemporaryChartAndLiveUpdatesContinue() = runTest {
        scenario("end-deadline") {
            passLive = true
            broker.watch("MESZ6", Timeframe.M1)
            runCurrent()
            val connection = base.market
            val original = broker.history("MESZ6", Timeframe.M1).last()
            omitEnd = true
            val pending = async { assertFailsWith<HistoryPageFailure> { read() } }
            advanceTimeBy(30_019)
            runCurrent()
            assertFalse(pending.isCompleted)
            assertEquals(0, cancelled)
            val next = original.timeMs + MINUTE
            connection.queue.send("""a[{"e":"chart","d":{"charts":[{"id":13,"s":"s","bars":[{"timestamp":"${Instant.fromEpochMilliseconds(next)}","open":5500,"high":5502,"low":5499,"close":5501}]}]}}]""")
            runCurrent()
            assertEquals(next, broker.history("MESZ6", Timeframe.M1).last().timeMs)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(PageIssue.EOH_TIMEOUT, pending.await().issue)
            assertEquals(1, cancelled)
            assertSame(connection, base.market)
            assertTrue(broker.market.value.connected)
            omitEnd = false
            read()
            assertEquals(2, sent.size)
            assertEquals(2, cancelled)
            assertEquals(next, broker.history("MESZ6", Timeframe.M1).last().timeMs)
        }
    }

    @Test fun unknownSubscriptionAfterAckTimeoutStillRetiresSocket() = runTest {
        scenario("ack-deadline") {
            omitAck = true
            val market = base.market
            val failure = assertFailsWith<HistoryPageFailure> { read() }
            assertEquals(PageIssue.ACK_TIMEOUT, failure.issue)
            assertEquals(1, sent.size)
            assertEquals(0, cancelled)
            assertTrue(market.queue.isClosedForSend)
            assertTrue(disk.isEmpty())
        }
    }

    @Test fun callersDeadlineRemainsCancellationAndLeavesNoOldPage() = runTest {
        scenario("caller-deadline") {
            omitEnd = true
            assertFailsWith<TimeoutCancellationException> { withTimeout(100) { read() } }
            runCurrent()
            assertEquals(1, cancelled)
            assertTrue(disk.isEmpty())
            omitEnd = false
            read()
            assertEquals(2, sent.size)
        }
    }

    @Test fun overlapRequiresProgressAndPreservesEveryBar() = runTest {
        scenario("overlap-progress") {
            rows = { n, times -> if (n == 1) times.takeLast(4) else times + (END - 4 * MINUTE) }
            read()
            assertEquals(2, sent.size)
            assertEquals(2, cancelled)
        }
        scenario("repeat-retry") {
            rows = { n, times -> if (n == 1) times.takeLast(4) else listOf(END - 4 * MINUTE) }
            assertEquals(PageIssue.REPEATED_PAGE, assertFailsWith<HistoryPageFailure> { read() }.issue)
            assertEquals(2, sent.size)
            assertTrue(disk.isEmpty())
            rows = { _, times -> times }
            read()
            assertEquals(3, sent.size)
        }
    }

    @Test fun invalidPageDoesNotProveCoverageAndCanBeReadAgain() = runTest {
        scenario("invalid-retry") {
            for (invalid in listOf(",null", """,{"timestamp":"2026-01-01T00:00:00Z","open":1,"high":2,"low":0,"close":1}""")) {
                extra = invalid
                assertEquals(PageIssue.INVALID_PACKET, assertFailsWith<HistoryPageFailure> { read() }.issue)
                assertTrue(disk.isEmpty())
            }
            extra = ""
            rows = { _, _ -> listOf(END) }
            assertEquals(PageIssue.NO_PROGRESS, assertFailsWith<HistoryPageFailure> { read() }.issue)
            rows = { _, times -> times }
            read()
            assertEquals(4, sent.size)
            assertEquals(4, cancelled)
        }
    }

    @Test fun rejectedCancellationIsRetainedAndRetriedWithNextCleanup() = runTest {
        scenario("cancel-retry") {
            rejectOneCancel = true
            assertEquals(PageIssue.CANCEL_FAILED, assertFailsWith<HistoryPageFailure> { read() }.issue)
            assertTrue(disk.isEmpty())
            read()
            assertEquals(2, sent.size)
            assertEquals(3, cancelled)
        }
    }

    @Test fun diagnosticsCountPhysicalSendsOnceForSharedTicketRead() = runTest {
        val log = mutableListOf<String>()
        ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope, log::add))
        try {
            scenario("trace") {
                penalty = { n, _ -> if (n == 1) """{"p-ticket":"opaque-private","p-time":0.75}""" else null }
                coroutineScope { List(3) { async { read() } }.awaitAll() }
                ApiDiagnostics.summary()
                assertEquals(2, sent.size)
                assertEquals(1, cancelled)
                val lines = log.filter { it.startsWith("HISTORY ") }
                assertEquals(1, lines.count { "getChart=2 cancelChart=1 result=OK" in it })
                assertTrue(lines.any { "valid=10 eoh=true" in it })
                assertTrue(lines.none { "opaque-private" in it || "synthetic-chart-user" in it })
            }
        } finally { ApiDiagnostics.disable() }
    }
}
