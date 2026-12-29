package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.CandleCache
import com.unitrading.broker.CandleCacheStore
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

    private fun holidayCalendar(close: Long, equity: Boolean = false): String {
        val products = """["CME:ES","CME:MES","CME:NQ","CME:MNQ","CME:RTY","CME:M2K","CME:6A","CME:6B","CME:6C","CME:6E","CME:6J","CME:6N","CME:6S","CBOT:YM","CBOT:MYM","CBOT:ZC","CBOT:ZN","NYMEX:CL","NYMEX:QM","NYMEX:MCL","COMEX:GC","COMEX:MGC","COMEX:SI","COMEX:SIL"]"""
        val monday = Instant.parse("2026-11-02T00:00:00Z").toEpochMilliseconds()
        val days = (0..140).mapNotNull { i ->
            val midnight = monday + i * 86_400_000L
            val date = yyyymmdd(midnight)
            if (i % 7 >= 5 || date == 20261225 || date == 20261126) return@mapNotNull null
            if (date == 20261127) {
                val hour = Timeframe.H1.millis
                // NQ and MNQ closed 90 minutes before MCL in both segments of this trade date.
                if (equity) return@mapNotNull "[$date,${midnight - 25 * hour},${midnight - 6 * hour},${midnight - hour},${midnight + 73 * hour / 4}]"
                return@mapNotNull "[$date,${midnight - 25 * hour},${midnight - 9 * hour / 2},${midnight - hour},${midnight + 79 * hour / 4}]"
            }
            val end = if (date == 20261224) close else midnight + 22 * Timeframe.H1.millis
            "[$date,${midnight - Timeframe.H1.millis},$end]"
        }
        return """{"schema":1,"groups":[{"products":$products,"days":$days}]}"""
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
            CmeTradingCalendars.install(CmeTradingCalendars.parse("c".repeat(64), holidayCalendar(close)))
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
            CmeTradingCalendars.install(CmeTradingCalendars.parse("d".repeat(64), holidayCalendar(earlyClose)))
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

    private val dailyFrame = Timeframe.D1
    private val dailySymbol = "@NQ"
    private fun timestamp(iso: String) = Instant.parse(iso).toEpochMilliseconds()
    private fun dailyRow(day: Int) = Candle(timestamp("2026-12-${day}T00:00:00Z"), 2823725, 2825775, 2822425, 2824650, day.toLong())

    private suspend fun TestScope.dailyChart(at: String, rows: List<Candle>, repair: Candle? = null,
        check: suspend (RithmicBroker, FakeRithmicServer, CandleCache) -> Unit) {
        val prior = CmeTradingCalendars.snapshots.value
        val close = timestamp("2026-12-24T18:15:00Z")
        val time = timestamp(at)
        val store = object : CandleCacheStore {
            val data = mutableMapOf<String, String>()
            override suspend fun read(key: String) = data[key]
            override suspend fun write(key: String, value: String) { data[key] = value }
        }
        val server = FakeRithmicServer().apply {
            knownSymbols["NQ"] = "CME"
            knownSymbols["NQH7"] = "CME"
            frontMonthSuffix = "H7"
            historyNow = { time }
            replayOverride = { request ->
                if (request.int(Rf.BAR_TYPE) != RithmicEnums.BAR_DAILY) emptyList()
                else if (repair != null && request.int(Rf.START_INDEX) == request.int(Rf.FINISH_INDEX)) listOf(repair)
                else rows.filter { yyyymmdd(it.timeMs) in request.int(Rf.START_INDEX)!!..request.int(Rf.FINISH_INDEX)!! }
            }
        }
        val env = RithmicEnvironment.TEST
        val broker = RithmicBroker(RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "anon", "test"),
            server, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            { time }, store, 10, 120, cacheIdentity = "days", onDemandHistory = true)
        try {
            CmeTradingCalendars.install(CmeTradingCalendars.parse("e".repeat(64), holidayCalendar(close, equity = true)))
            broker.connect()
            broker.searchInstruments("NQ")
            broker.watch(dailySymbol, dailyFrame)
            runCurrent()
            check(broker, server, CandleCache(store, "rithmic-v4-days"))
        } finally {
            broker.disconnect()
            CmeTradingCalendars.install(prior)
        }
    }

    @Test fun earlyCloseCompletesAtTheExchangeBoundaryAndTheWeekendEndsAtTheLastTradingDate() = runTest {
        val rows = listOf(dailyRow(23), dailyRow(24))
        for (at in listOf("2026-12-24T18:15:00Z", "2026-12-26T17:00:00Z", "2026-12-27T22:59:59Z")) {
            dailyChart(at, rows) { broker, server, cache ->
                assertEquals(20261224, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first().int(Rf.FINISH_INDEX))
                assertEquals(rows, broker.history(dailySymbol, dailyFrame))
                assertEquals(rows, cache.read(dailySymbol to dailyFrame, timestamp(at)))
                assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
            }
        }
    }

    @Test fun sundayReopenRequestsMondayBeforeUtcMidnightAndKeepsItOffDisk() = runTest {
        val now = "2026-12-27T23:01:00Z"
        val rows = listOf(dailyRow(24), dailyRow(28))
        dailyChart(now, rows) { broker, server, cache ->
            assertEquals(20261228, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first().int(Rf.FINISH_INDEX))
            assertEquals(rows, broker.history(dailySymbol, dailyFrame))
            assertEquals(rows.take(1), cache.read(dailySymbol to dailyFrame, timestamp(now)))
            assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
        }
    }

    @Test fun emptyHolidayPlaceholderDoesNotDiscardAdjacentDailyBarsOrRequireEveryCalendarDate() = runTest {
        val missing = Candle(dailyRow(25).timeMs, 0, 0, 0, 0, 0)
        for (valid in listOf(listOf(dailyRow(23), dailyRow(24), dailyRow(28)), listOf(dailyRow(23), dailyRow(28)))) {
            dailyChart("2026-12-29T03:30:00Z", valid + missing) { broker, _, _ ->
                assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
                assertEquals(valid, broker.history(dailySymbol, dailyFrame))
                assertEquals(valid, broker.historicalRange(dailySymbol, dailyFrame,
                    dailyRow(23).timeMs, dailyRow(29).timeMs).candles)
            }
        }
    }

    @Test fun incompleteActiveSnapshotDoesNotPreventLoadingThePriorDailyCloses() = runTest {
        val closed = listOf(dailyRow(24), dailyRow(28))
        val now = "2026-12-29T04:13:06Z"
        dailyChart(now, closed + dailyRow(29).copy(open = 0)) { broker, server, cache ->
            assertEquals(closed, broker.history(dailySymbol, dailyFrame))
            assertEquals(closed, cache.read(dailySymbol to dailyFrame, timestamp(now)))
            assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
            assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size)
        }
    }

    @Test fun badClosedDayIsRepairedByOneRequestForItsNativeDateOnly() = runTest {
        val now = "2026-12-29T04:13:06Z"
        val rows = listOf(dailyRow(23), dailyRow(24), dailyRow(28))
        dailyChart(now, rows.map { if (it == dailyRow(24)) it.copy(low = 0) else it }, dailyRow(24)) { broker, server, cache ->
            assertEquals(rows, broker.history(dailySymbol, dailyFrame))
            assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
            assertEquals(rows, cache.read(dailySymbol to dailyFrame, timestamp(now)))
            val repair = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).drop(1).single()
            assertEquals("NQ", repair.str(Rf.SYMBOL))
            assertEquals(20261224, repair.int(Rf.START_INDEX))
            assertEquals(20261224, repair.int(Rf.FINISH_INDEX))
        }
    }

    @Test fun invalidDailyPriceOnATradingDayIsStillAnError() = runTest {
        dailyChart("2026-12-29T03:30:00Z", listOf(dailyRow(23), dailyRow(24).copy(low = 0))) { broker, _, _ ->
            assertEquals(ChartHistoryIssue.FAILED, broker.chartHistoryIssue(dailySymbol, dailyFrame))
            assertTrue(broker.history(dailySymbol, dailyFrame).isEmpty())
        }
    }

    private fun november(day: Int) = dailyRow(day).copy(timeMs = timestamp("2026-11-${day}T00:00:00Z"))

    @Test fun thanksgivingWeeklyChartSharesDailyHistoryAndHandlesLiveReplacements() = runTest {
        val at = "2026-11-30T15:00:00Z"
        val rows = listOf(november(23), november(24), november(25), november(27), november(30))
        dailyChart(at, rows) { broker, server, _ ->
            val week = dailySymbol to Timeframe.W1
            broker.watchAll(listOf(week, dailySymbol to dailyFrame)); runCurrent()
            val closed = rows.first().copy(volume = 99)
            assertEquals(listOf(closed, rows.last()), broker.history(dailySymbol, Timeframe.W1))
            assertEquals(rows, broker.history(dailySymbol, Timeframe.D1))
            broker.watch(dailySymbol, Timeframe.W1); runCurrent()
            val updates = server.requests(Rt.REQUEST_TIME_BAR_UPDATE)
            assertEquals(1, updates.size)
            assertEquals(RithmicEnums.BAR_DAILY, updates.single().int(Rf.BAR_TYPE))
            assertEquals(1L, parseTicks(updates.single(), Rf.BAR_PERIOD))
            assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).all { it.int(Rf.BAR_PERIOD) == 1 })
            val past = broker.historicalRange(dailySymbol, Timeframe.W1, november(23).timeMs, november(30).timeMs)
            assertEquals(listOf(closed), past.candles)
            assertEquals(listOf(closed), broker.cachedHistory(dailySymbol, Timeframe.W1).candles)
            repeat(2) {
                server.plant(RithmicEnums.INFRA_HISTORY).push {
                    int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, "NQH7"); string(Rf.EXCHANGE, "CME")
                    int32(Rf.BAR_TYPE, RithmicEnums.BAR_DAILY); string(Rf.BAR_PERIOD, "1")
                    int32(Rf.BAR_MARKER, 20261130)
                    double(Rf.OPEN_PRICE, 28237.25); double(Rf.HIGH_PRICE, 28260.0)
                    double(Rf.LOW_PRICE, 28224.25); double(Rf.CLOSE_PRICE, 28250.0)
                    int64(Rf.BAR_VOLUME, 49L)
                }
                runCurrent()
            }
            assertEquals(listOf(closed, rows.last().copy(high = 2826000, close = 2825000, volume = 49)),
                broker.history(dailySymbol, Timeframe.W1))
            assertEquals(listOf(closed), broker.cachedHistory(dailySymbol, Timeframe.W1).candles)
        }
    }

    @Test fun thanksgivingPauseAndReopenDoNotFinalizeTheCombinedNativeDay() = runTest {
        val rows = listOf(november(25), november(27))
        for (at in listOf("2026-11-26T18:00:00Z", "2026-11-26T22:59:59Z", "2026-11-26T23:00:00Z",
            "2026-11-27T18:14:59.999Z")) {
            dailyChart(at, rows) { broker, server, cache ->
                assertEquals(20261127, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first().int(Rf.FINISH_INDEX))
                assertEquals(rows.take(1), cache.read(dailySymbol to dailyFrame, timestamp(at)), at)
                assertEquals(rows, broker.history(dailySymbol, dailyFrame))
                assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
            }
        }
    }

    @Test fun thanksgivingEarlierNativeLabelCannotBeCertifiedByUtcMidnight() = runTest {
        val at = "2026-11-27T00:00:00Z"
        val prior = listOf(november(25))
        for (rows in listOf(prior + november(26), prior + november(26) + november(27))) {
            dailyChart(at, rows) { broker, _, cache ->
                assertEquals(rows, broker.history(dailySymbol, dailyFrame))
                assertEquals(prior, cache.read(dailySymbol to dailyFrame, timestamp(at)))
                assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
            }
        }
    }

    @Test fun incompleteThanksgivingSnapshotDuringTheSecondSegmentDoesNotTriggerClosedDayRepair() = runTest {
        val at = "2026-11-27T11:00:00Z"
        val rows = listOf(november(25), november(27))
        dailyChart(at, rows + november(26).copy(open = 0)) { broker, server, cache ->
            assertEquals(rows, broker.history(dailySymbol, dailyFrame))
            assertEquals(rows.take(1), cache.read(dailySymbol to dailyFrame, timestamp(at)))
            assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size)
            assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
            assertEquals(rows, broker.historicalRange(dailySymbol, dailyFrame, november(25).timeMs, timestamp(at)).candles)
            assertEquals(2, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size)
        }
    }

    @Test fun thanksgivingFinalCloseKeepsCombinedOrSplitDatesAndReopensOnMonday() = runTest {
        for (rows in listOf(listOf(november(25), november(27)), listOf(november(25), november(26), november(27)))) {
            for (at in listOf("2026-11-27T18:15:00Z", "2026-11-29T22:59:59Z", "2026-11-29T23:00:00Z")) {
                val reopened = at == "2026-11-29T23:00:00Z"
                dailyChart(at, rows + november(30)) { broker, server, cache ->
                    assertEquals(if (reopened) 20261130 else 20261127,
                        server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first().int(Rf.FINISH_INDEX))
                    assertEquals(if (reopened) rows + november(30) else rows, broker.history(dailySymbol, dailyFrame))
                    assertEquals(rows, cache.read(dailySymbol to dailyFrame, timestamp(at)))
                    assertNull(broker.chartHistoryIssue(dailySymbol, dailyFrame))
                }
            }
        }
    }
}
