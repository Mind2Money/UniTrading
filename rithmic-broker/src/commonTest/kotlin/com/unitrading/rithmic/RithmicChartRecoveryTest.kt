package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.CandleCache
import com.unitrading.broker.CandleCacheStore
import com.unitrading.broker.CachedCandleHistory
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.ChartHistoryIssue
import com.unitrading.broker.CmeTradingCalendars
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

internal fun rithmicHolidayCalendar(close: Long = Instant.parse("2026-12-24T18:45:00Z").toEpochMilliseconds(), equity: Boolean = false): String {
    val products = """["CME:ES","CME:MES","CME:NQ","CME:MNQ","CME:RTY","CME:M2K","CME:6A","CME:6B","CME:6C","CME:6E","CME:6J","CME:6N","CME:6S","CBOT:YM","CBOT:MYM","CBOT:ZC","CBOT:ZN","NYMEX:CL","NYMEX:QM","NYMEX:MCL","COMEX:GC","COMEX:MGC","COMEX:SI","COMEX:SIL"]"""
    val monday = Instant.parse("2026-11-02T00:00:00Z").toEpochMilliseconds()
    val days = (0..140).mapNotNull { i ->
        val midnight = monday + i * 86_400_000L
        val date = yyyymmdd(midnight)
        if (i % 7 >= 5 || date == 20261225 || date == 20261126) return@mapNotNull null
        if (date == 20261127) {
            val hour = Timeframe.H1.millis
            if (equity) return@mapNotNull "[$date,${midnight - 25 * hour},${midnight - 6 * hour},${midnight - hour},${midnight + 73 * hour / 4}]"
            return@mapNotNull "[$date,${midnight - 25 * hour},${midnight - 9 * hour / 2},${midnight - hour},${midnight + 79 * hour / 4}]"
        }
        val end = if (date == 20261224) close else midnight + 22 * Timeframe.H1.millis
        "[$date,${midnight - Timeframe.H1.millis},$end]"
    }
    return """{"schema":1,"groups":[{"products":$products,"days":$days}]}"""
}

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicChartRecoveryTest {
    // Match the application login path, which does not supply a disk candle store.
    private suspend fun TestScope.connect(server: FakeRithmicServer, now: Long = FAKE_TIME): RithmicBroker {
        val env = RithmicEnvironment.TEST
        val credentials = RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "tester@example.com", "test-password")
        val broker = RithmicBroker(credentials, server, backgroundScope, { now })
        broker.connect()
        runCurrent()
        return broker
    }

    private fun FakeRithmicServer.minuteRequests() = requests(Rt.REQUEST_TIME_BAR_REPLAY).filter {
        it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 1
    }

    @Test fun saturdayColdStartReadsThroughTheChristmasEveEarlyCloseOnTheFirstPage() = runTest {
        val original = CmeTradingCalendars.snapshots.value
        val close = Instant.parse("2026-12-24T18:45:00Z").toEpochMilliseconds()
        val saturday = Instant.parse("2026-12-26T13:02:00Z").toEpochMilliseconds()
        val server = FakeRithmicServer().apply {
            knownSymbols["MCLG7"] = "NYMEX"
            frontMonthNoData = true
            filterHistoryRange = true
            historyNow = { close }
        }
        try {
            CmeTradingCalendars.install(CmeTradingCalendars.parse("c".repeat(64), rithmicHolidayCalendar(close)))
            val broker = connect(server, saturday)
            broker.searchInstruments("MCL")
            broker.watch("@MCL", Timeframe.M1)
            runCurrent()
            val requests = server.minuteRequests()
            assertEquals("MCL", requests.first().str(Rf.SYMBOL))
            // This system has no bare product history and must fall back to its current month.
            for (request in listOf(requests.first(), requests.first { it.str(Rf.SYMBOL) == "MCLG7" })) {
                assertEquals("NYMEX", request.str(Rf.EXCHANGE))
                assertTrue(request.int(Rf.START_INDEX)!!.toLong() * 1_000 < close)
                assertTrue(request.int(Rf.FINISH_INDEX)!!.toLong() * 1_000 in close..(close + Timeframe.M1.millis))
            }
            val expected = (server.bars downTo 1).map { close - it * Timeframe.M1.millis }
            assertEquals(expected, broker.history("@MCL", Timeframe.M1).map { it.timeMs })
            assertNull(broker.chartHistoryIssue("@MCL", Timeframe.M1))
        } finally {
            CmeTradingCalendars.install(original)
        }
    }

    @Test fun aBreakWithinTheSameTradeDateKeepsTheFirstSegmentOfThatDate() = runTest {
        val original = CmeTradingCalendars.snapshots.value
        val firstClose = Instant.parse("2026-11-26T19:30:00Z").toEpochMilliseconds()
        val server = FakeRithmicServer().apply {
            knownSymbols["MCLG7"] = "NYMEX"
            filterHistoryRange = true
            historyNow = { firstClose }
        }
        try {
            val earlyClose = Instant.parse("2026-12-24T18:45:00Z").toEpochMilliseconds()
            CmeTradingCalendars.install(CmeTradingCalendars.parse("d".repeat(64), rithmicHolidayCalendar(earlyClose)))
            val broker = connect(server, firstClose + Timeframe.H1.millis)
            broker.searchInstruments("MCL")
            broker.watch("MCLG7", Timeframe.M1)
            runCurrent()
            val request = server.minuteRequests().first()
            assertTrue(request.int(Rf.FINISH_INDEX)!!.toLong() * 1_000 in firstClose..(firstClose + Timeframe.M1.millis))
            assertEquals(firstClose - Timeframe.M1.millis, broker.history("MCLG7", Timeframe.M1).last().timeMs)
        } finally {
            CmeTradingCalendars.install(original)
        }
    }

    @Test fun withoutCalendarCoverageEmptyWeekendPagesStillLeadToThePreviousSession() = runTest {
        val close = Instant.parse("2026-12-24T18:45:00Z").toEpochMilliseconds()
        val saturday = Instant.parse("2026-12-26T13:02:00Z").toEpochMilliseconds()
        val server = FakeRithmicServer().apply {
            knownSymbols["MCLG7"] = "NYMEX"
            filterHistoryRange = true
            historyNow = { close }
        }
        val broker = connect(server, saturday)
        broker.searchInstruments("MCL")
        broker.watch("MCLG7", Timeframe.M1)
        runCurrent()
        assertTrue(server.minuteRequests().first().int(Rf.START_INDEX)!!.toLong() * 1_000 > close)
        assertEquals(close - Timeframe.M1.millis, broker.history("MCLG7", Timeframe.M1).last().timeMs)
        assertNull(broker.chartHistoryIssue("MCLG7", Timeframe.M1))
    }

    private suspend fun TestScope.verifyHistoryOnly(server: FakeRithmicServer) {
        val broker = connect(server)
        broker.watch("MESZ6", Timeframe.M1)
        runCurrent()
        val lastClose = barStart(FAKE_TIME, Timeframe.M1)
        val expected = (server.bars downTo 1).map { lastClose - it * Timeframe.M1.millis }
        assertEquals(expected, broker.history("MESZ6", Timeframe.M1).map { it.timeMs })
        assertEquals(ChartHistoryIssue.LIVE_UNAVAILABLE, broker.chartHistoryIssue("MESZ6", Timeframe.M1))

        server.rejectQuoteSubscription = false
        server.rejectTimeBarSubscription = false
        broker.retryChartHistory("MESZ6", Timeframe.M1)
        runCurrent()
        assertNull(broker.chartHistoryIssue("MESZ6", Timeframe.M1))
        assertEquals(expected, broker.history("MESZ6", Timeframe.M1).map { it.timeMs })
    }

    @Test fun rejectedLiveBarsStillAllowClosedHistory() = runTest {
        verifyHistoryOnly(FakeRithmicServer().apply { rejectTimeBarSubscription = true })
    }

    @Test fun rejectedQuotesStillAllowClosedHistory() = runTest {
        verifyHistoryOnly(FakeRithmicServer().apply { rejectQuoteSubscription = true })
    }

    @Test fun emptyAliasAndMonthDoNotPinTheRetryToTheMonth() = runTest {
        val server = FakeRithmicServer().apply { frontMonthAlias = true; aliasBars = 0; bars = 0 }
        val broker = connect(server)
        broker.searchInstruments("MES")
        broker.watch("@MES", Timeframe.M1)
        runCurrent()
        assertTrue(broker.history("@MES", Timeframe.M1).isEmpty())
        assertEquals(ChartHistoryIssue.EMPTY, broker.chartHistoryIssue("@MES", Timeframe.M1))
        val first = server.minuteRequests()
        assertEquals(listOf("MES", "MESZ6"), first.map { it.str(Rf.SYMBOL) }.distinct())

        server.aliasBars = 5
        broker.retryChartHistory("@MES", Timeframe.M1)
        runCurrent()
        assertEquals("MES", server.minuteRequests().drop(first.size).first().str(Rf.SYMBOL))
        assertEquals(server.aliasBars, broker.history("@MES", Timeframe.M1).size)
        assertNull(broker.chartHistoryIssue("@MES", Timeframe.M1))
    }

    @Test fun rejectedReplayStaysOnItsSeriesAndDoesNotFallBackToTheMonth() = runTest {
        val server = FakeRithmicServer().apply {
            frontMonthAlias = true
            knownSymbols["MNQZ6"] = "CME"
            rejectTimeReplay = { it.str(Rf.SYMBOL) == "MES" && it.int(Rf.BAR_PERIOD) == 1 }
        }
        val broker = connect(server)
        broker.searchInstruments("MES")
        broker.watchAll(listOf("@MES" to Timeframe.M1, "MNQZ6" to Timeframe.M1, "@MES" to Timeframe.M5))
        runCurrent()
        assertTrue(broker.history("@MES", Timeframe.M1).isEmpty())
        assertEquals(ChartHistoryIssue.REJECTED, broker.chartHistoryIssue("@MES", Timeframe.M1))
        assertTrue(server.minuteRequests().none { it.str(Rf.SYMBOL) == "MESZ6" })
        assertTrue(broker.history("MNQZ6", Timeframe.M1).isNotEmpty())
        assertNull(broker.chartHistoryIssue("MNQZ6", Timeframe.M1))
        assertTrue(broker.history("@MES", Timeframe.M5).isNotEmpty())
        assertNull(broker.chartHistoryIssue("@MES", Timeframe.M5))
    }

    @Test fun replayCode14IsServiceUnavailableAndSuccessfulRetryClearsIt() = runTest {
        val server = FakeRithmicServer().apply {
            rejectTimeReplayCode = "14"
            rejectTimeReplay = { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 1 }
        }
        val broker = connect(server)
        broker.watch("MESZ6", Timeframe.M1)
        runCurrent()
        assertTrue(broker.market.value.connected)
        assertEquals(ChartHistoryIssue.UNAVAILABLE, broker.chartHistoryIssue("MESZ6", Timeframe.M1))
        assertTrue(broker.history("MESZ6", Timeframe.M1).isEmpty())
        assertNull(broker.chartHistoryIssue("MESZ6", Timeframe.M5))
        assertNull(broker.chartHistoryIssue("MESH7", Timeframe.M1))
        val message = broker.market.value.statusMessage.orEmpty()
        assertTrue("历史" in message && "暂不可用" in message)
        assertTrue(!message.contains("unknown request", ignoreCase = true))
        assertTrue("权限" !in message && "当前K线正在补齐" !in message)
        assertEquals(1, server.minuteRequests().size)

        server.rejectTimeReplay = null
        broker.retryChartHistory("MESZ6", Timeframe.M1)
        runCurrent()
        assertNull(broker.chartHistoryIssue("MESZ6", Timeframe.M1))
        assertTrue(broker.history("MESZ6", Timeframe.M1).isNotEmpty())
        assertTrue("暂不可用" !in broker.market.value.statusMessage.orEmpty())
    }

    @Test fun malformedReplayReportsFailureWithoutPublishingTheRemainingRows() = runTest {
        val server = FakeRithmicServer().apply { malformedTimeReplay = { true } }
        val broker = connect(server)
        broker.watch("MESZ6", Timeframe.M1)
        runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.M1).isEmpty())
        assertEquals(ChartHistoryIssue.FAILED, broker.chartHistoryIssue("MESZ6", Timeframe.M1))
    }

    @Test fun silentHistoryConnectionReportsTimeoutWhileQuotesRemainConnected() = runTest {
        val server = FakeRithmicServer().apply {
            silentTimeReplay = { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE }
        }
        val broker = connect(server)
        broker.watch("MESZ6", Timeframe.M1)
        runCurrent()
        assertTrue(server.minuteRequests().isNotEmpty())
        advanceTimeBy(60_001)
        runCurrent()
        assertTrue(broker.market.value.connected)
        assertTrue(broker.history("MESZ6", Timeframe.M1).isEmpty())
        assertEquals(ChartHistoryIssue.TIMEOUT, broker.chartHistoryIssue("MESZ6", Timeframe.M1))
    }

    private val symbol = "@NQ"
    private val h = Timeframe.H1.millis
    private val d = Timeframe.D1.millis
    private fun time(iso: String) = Instant.parse(iso).toEpochMilliseconds()
    private val winter = time("2026-12-29T00:00:00Z")
    private val friday = time("2026-11-27T00:00:00Z")
    private val christmas = time("2026-12-24T00:00:00Z")

    private fun hours(open: Long, count: Int, base: Long = 2800000L) = List(count) { i ->
        val p = base + 25 * i
        Candle(open + i * h, p, p + 50, p - 25, p + 25, 1)
    }

    private fun expected(marker: Long, n: Int, base: Long = 2800000L) =
        Candle(marker, base, base + 25 * (n + 1), base - 25, base + n * 25, n.toLong())

    private suspend fun TestScope.dailyChart(at: Long, rows: List<Candle>, frame: Timeframe = Timeframe.D1,
        check: suspend (RithmicBroker, FakeRithmicServer) -> Unit) {
        val prior = CmeTradingCalendars.snapshots.value
        val store = object : CandleCacheStore {
            val data = mutableMapOf<String, String>()
            override suspend fun read(key: String) = data[key]
            override suspend fun write(key: String, value: String) { data[key] = value }
        }
        // Migrating users may already have a conflicting close in the old D1 or W namespace.
        for (old in listOf(Timeframe.D1, Timeframe.W1))
            CandleCache(store, "rithmic-v4-days").write(symbol to old, listOf(expected(friday - 4*d, 1, 100)))
        val server = FakeRithmicServer().apply {
            knownSymbols["NQ"] = "CME"
            knownSymbols["NQH7"] = "CME"
            frontMonthSuffix = "H7"
            historyNow = { at }
            rejectTimeReplay = { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_DAILY }
            replayOverride = { request ->
                val from = request.int(Rf.START_INDEX)!!.toLong() * 1000
                val end = request.int(Rf.FINISH_INDEX)!!.toLong() * 1000
                if (request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && request.int(Rf.BAR_PERIOD) == 60)
                    rows.filter { it.timeMs + h in from..end }.reversed()
                else if (request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && request.int(Rf.BAR_PERIOD) == 1) {
                    rows.flatMap { c ->
                        val open = barStart(c.timeMs + h - 1, Timeframe.H1)
                        val close = minOf(open + h, CmeTradingCalendars.schedule(symbol)?.at(open)?.closeMs ?: Long.MAX_VALUE)
                        (open until close step 60_000L).map { t -> c.copy(timeMs = t, volume = if (t == open) c.volume else 0L) }
                    }.filter { it.timeMs + 60_000L in from..end }
                } else emptyList()
            }
        }
        val env = RithmicEnvironment.TEST
        val broker = RithmicBroker(RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "anon", "test"),
            server, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            { at }, store, 250, 500, cacheIdentity = "days", onDemandHistory = true)
        try {
            CmeTradingCalendars.install(CmeTradingCalendars.parse("e".repeat(64), rithmicHolidayCalendar(christmas + 73*h/4, equity = true)))
            broker.connect()
            broker.searchInstruments("NQ")
            broker.watch(symbol, frame)
            runCurrent()
            advanceTimeBy(6_000); runCurrent()
            check(broker, server)
            for (type in listOf(Rt.REQUEST_TIME_BAR_REPLAY, Rt.REQUEST_TIME_BAR_UPDATE))
                assertTrue(server.requests(type).none { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_DAILY })
        } finally {
            broker.disconnect()
            CmeTradingCalendars.install(prior)
        }
    }

    @Test fun winterDayMergesTwelveAndElevenHoursAndExcludesMaintenance() = runTest {
        val open = winter - h
        val rows = hours(open, 23) + hours(open + 23*h, 1, 9999900)
        dailyChart(winter + 23*h, rows) { broker, server ->
            val key = symbol to Timeframe.D1
            broker.watchAll(listOf(key, symbol to RITHMIC_HALF_DAY, symbol to Timeframe.W1))
            runCurrent()
            assertEquals(listOf(expected(open, 12), expected(open + 12*h, 11, 2800300)), broker.history(symbol, RITHMIC_HALF_DAY))
            val day = listOf(expected(winter, 23))
            assertEquals(day, broker.history(symbol, Timeframe.D1))
            assertEquals(day, broker.cachedHistory(symbol, Timeframe.D1).candles)
            assertEquals(day, broker.historicalRange(symbol, Timeframe.D1, winter, winter + d).candles)
            assertEquals(listOf(1), server.requests(Rt.REQUEST_TIME_BAR_UPDATE).map { it.int(Rf.BAR_PERIOD) })
            assertNull(broker.chartHistoryIssue(symbol, Timeframe.D1))
        }
    }

    @Test fun duringTheFirstHalfShowTheOpenDayWithoutWritingItAsClosed() = runTest {
        val rows = hours(winter - d - h, 23) + hours(winter - h, 6)
        dailyChart(winter + 4*h, rows) { broker, _ ->
            val closed = expected(winter - d, 23)
            assertEquals(listOf(closed, expected(winter, 5)), broker.history(symbol, Timeframe.D1))
            assertEquals(listOf(closed), broker.cachedHistory(symbol, Timeframe.D1).candles)
        }
    }

    @Test fun earlyCloseIncludesTheLastQuarterHourAndStopsForChristmas() = runTest {
        val close = christmas + 73*h/4
        val rows = hours(christmas - h, 19) + hours(close - h, 1, 2800475)
        for (at in listOf(close, christmas + 2*d, christmas + 4*d - h - 1)) {
            dailyChart(at, rows) { broker, _ ->
                val day = listOf(expected(christmas, 20))
                assertEquals(day, broker.history(symbol, Timeframe.D1))
                assertEquals(day, broker.cachedHistory(symbol, Timeframe.D1).candles)
                assertEquals(day, broker.historicalRange(symbol, Timeframe.D1, christmas, christmas + 4*d).candles)
                assertTrue(broker.historicalRange(symbol, Timeframe.D1, christmas + d, christmas + 4*d).candles.isEmpty())
            }
        }
    }

    @Test fun sundayEveningIsAlreadyMondayBeforeUtcMidnight() = runTest {
        val monday = christmas + 4*d
        dailyChart(monday - h - 1000, hours(christmas - h, 20)) { broker, server ->
            server.plant(RithmicEnums.INFRA_TICKER).push {
                int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "NQH7")
                double(Rf.TRADE_PRICE, 28250.0); int32(Rf.TRADE_SIZE, 12)
                int32(Rf.SSBOE, ((monday - h + 1000) / 1000).toInt())
            }
            runCurrent()
            assertEquals(listOf(christmas, monday), broker.history(symbol, Timeframe.D1).map { it.timeMs })
            assertEquals(2825000L, broker.history(symbol, Timeframe.D1).last().open)
            assertEquals(listOf(christmas), broker.cachedHistory(symbol, Timeframe.D1).candles.map { it.timeMs })
        }
    }

    private fun thanksgivingHours() = hours(friday - 25*h, 19) + hours(friday - h, 20, 2800475)
    @Test fun thanksgivingPauseAndReopenDoNotSealTheDay() = runTest {
        for (at in listOf(friday - 6*h, friday - h, friday, friday + 18*h)) {
            dailyChart(at, thanksgivingHours()) { broker, _ ->
                val count = 19 + ((at - friday + h) / h).coerceAtLeast(0).toInt()
                assertEquals(listOf(expected(friday, count)), broker.history(symbol, Timeframe.D1))
                assertTrue(broker.cachedHistory(symbol, Timeframe.D1).candles.isEmpty())
                assertNull(broker.chartHistoryIssue(symbol, Timeframe.D1))
            }
        }
    }

    @Test fun oneDatePageIncludesBothThanksgivingSessionsAndNoPlaceholderForThursday() = runTest {
        val rows = thanksgivingHours() + hours(friday - 5*h, 2, 9999900)
        dailyChart(friday + d, rows) { broker, server ->
            val days = listOf(expected(friday, 39))
            assertEquals(days, broker.history(symbol, Timeframe.D1))
            val before = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
            assertEquals(days, broker.historicalRange(symbol, Timeframe.D1, friday, friday + d).candles)
            // Inspect the hourly day page itself. Independent close checks can finish later
            // and use an exclusive start (+1 second) rather than the page's opening time.
            val page = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).drop(before).single {
                it.int(Rf.BAR_PERIOD) == 60 && it.int(Rf.START_INDEX)!! % 60 == 0
            }
            assertEquals((friday - 25*h)/1000, page.int(Rf.START_INDEX)?.toLong())
            assertEquals(days, broker.cachedHistory(symbol, Timeframe.D1).candles)
            assertTrue(broker.historicalRange(symbol, Timeframe.D1, friday - d, friday).candles.isEmpty())
            broker.watch(symbol, RITHMIC_HALF_DAY); runCurrent()
            assertEquals(listOf(12L, 7L, 12L, 8L), broker.history(symbol, RITHMIC_HALF_DAY).map { it.volume })
        }
    }

    @Test fun weeklyViewUsesTheVerySameDaysAndHoursWithoutNativeDailyRequests() = runTest {
        val monday = friday - 4*d
        val source = (0..2).flatMap { hours(monday + it*d - h, 23) } + thanksgivingHours()
        dailyChart(friday + d, source, Timeframe.W1) { broker, server ->
            val week = listOf(expected(monday, 39).copy(volume = 108L))
            assertEquals(week, broker.history(symbol, Timeframe.W1))
            assertEquals(week, broker.cachedHistory(symbol, Timeframe.W1).candles)
            assertEquals(week, broker.historicalRange(symbol, Timeframe.W1, monday, monday+7*d).candles)
            broker.watchAll(listOf(symbol to Timeframe.D1, symbol to Timeframe.W1, symbol to RITHMIC_HALF_DAY))
            runCurrent()
            assertEquals(4, broker.history(symbol, Timeframe.D1).size)
            assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
            assertEquals(week, broker.history(symbol, Timeframe.W1))
        }
    }

    @Test fun aCorrectionInTheFirstHalfReplacesOldExtremaAndVolumeInBothViews() = runTest {
        val open = winter - h
        val source = hours(open, 18).toMutableList()
        source[0] = source[0].copy(low = 10000, high = 9999900, volume = 500)
        dailyChart(open + 18*h, source) { broker, server ->
            broker.watchAll(listOf(symbol to Timeframe.W1, symbol to Timeframe.D1))
            runCurrent()
            assertEquals(517L, broker.history(symbol, Timeframe.D1).single().volume)
            repeat(2) {
                server.plant(RithmicEnums.INFRA_HISTORY).push {
                    int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, "NQH7"); string(Rf.EXCHANGE, "CME")
                    int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, "3600")
                    int32(Rf.BAR_MARKER, ((open + h)/1000).toInt())
                    double(Rf.OPEN_PRICE, 28000.0); double(Rf.HIGH_PRICE, 28000.50)
                    double(Rf.LOW_PRICE, 27999.75); double(Rf.CLOSE_PRICE, 28000.25); int64(Rf.BAR_VOLUME, 1)
                }
                runCurrent()
            }
            assertEquals(expected(winter, 18), broker.history(symbol, Timeframe.D1).single())
            assertEquals(expected(winter - d, 18), broker.history(symbol, Timeframe.W1).single())
            assertTrue(broker.cachedHistory(symbol, Timeframe.D1).candles.isEmpty())
        }
    }

    @Test fun partialLeadingDaysAndGapsDoNotBecomeCheckpoints() = runTest {
        val open = winter - h
        val rows = hours(open, 23)
        val complete = CachedCandleHistory()
        val snapshot = CmeTradingCalendars.snapshots.value
        val broken = CachedCandleHistory(rows, listOf(
            CandleHistorySpan(open, open + 12*h),
            CandleHistorySpan(open + 13*h, open + 23*h)))
        assertTrue(cachedRithmicDays(symbol, broken, complete, winter + d, snapshot).candles.isEmpty())
        assertTrue(rithmicTradingDays(symbol, rows, open + h, snapshot).isEmpty())
        assertEquals(listOf(expected(winter, 23)), rithmicTradingDays(symbol, rows, open, snapshot))
    }

    @Test fun chicagoTemplateUsesSummerHoursAndWinterHoursWithoutPublishedDates() {
        val snapshot = CmeTradingCalendars.snapshots.value
        val summer = time("2026-07-15T00:00:00Z")
        for ((date, offset) in listOf(summer to 2, winter to 1)) {
            val start = date - offset*h
            assertEquals(listOf(expected(date, 23)), rithmicTradingDays("@MNQ", hours(start, 24), start, snapshot))
            assertEquals(listOf(start, start+12*h), rithmicHalfDays("@MNQ", hours(start, 24), start, snapshot).map { it.timeMs })
        }
    }

    @Test fun dailyPagesReuseOneCalendarBoundedReadAndDoNotTrustOldNativePrices() = runTest {
        val now = winter + 17*h
        dailyChart(now, hours(winter - h, 18)) { broker, server ->
            val first = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first {
                it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 60
            }
            val calendar = CmeTradingCalendars.schedule(symbol)!!
            val start = first.int(Rf.START_INDEX)!!.toLong() * 1000
            assertEquals(calendar.dayAtOrBefore(start)?.start, start)
            assertTrue(broker.cachedHistory(symbol, Timeframe.D1).candles.isEmpty())
            val old = expected(christmas, 20)
            broker.cacheHistory(symbol, Timeframe.D1, CandleHistorySpan(christmas, winter + d),
                listOf(old, expected(winter, 18)), false)
            assertEquals(listOf(old), broker.cachedHistory(symbol, Timeframe.D1).candles)
            val before = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
            broker.historicalRange(symbol, Timeframe.D1, christmas, winter + d)
            assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size - before)
        }
    }

    @Test fun corruptInSessionHoursAreNotSavedAsSuccessfulDailyReplay() = runTest {
        dailyChart(winter + 22*h, hours(winter - h, 23).mapIndexed { i, row ->
            if (i == 7) row.copy(low = 0L) else row
        }) { broker, _ ->
            assertEquals(ChartHistoryIssue.FAILED, broker.chartHistoryIssue(symbol, Timeframe.D1))
            assertTrue(broker.cachedHistory(symbol, Timeframe.D1).candles.isEmpty())
            assertTrue(broker.history(symbol, Timeframe.D1).isEmpty())
        }
    }
}
