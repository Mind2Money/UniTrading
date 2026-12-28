package com.unitrading.rithmic

import com.unitrading.broker.ChartHistoryIssue
import com.unitrading.broker.CmeTradingCalendars
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

internal fun rithmicHolidayCalendar(close: Long = Instant.parse("2026-12-24T18:45:00Z").toEpochMilliseconds()): String {
    val products = """["CME:ES","CME:MES","CME:NQ","CME:MNQ","CME:RTY","CME:M2K","CME:6A","CME:6B","CME:6C","CME:6E","CME:6J","CME:6N","CME:6S","CBOT:YM","CBOT:MYM","CBOT:ZC","CBOT:ZN","NYMEX:CL","NYMEX:QM","NYMEX:MCL","COMEX:GC","COMEX:MGC","COMEX:SI","COMEX:SIL"]"""
    val monday = Instant.parse("2026-11-02T00:00:00Z").toEpochMilliseconds()
    val days = (0..140).mapNotNull { i ->
        val midnight = monday + i * 86_400_000L
        val date = yyyymmdd(midnight)
        if (i % 7 >= 5 || date == 20261225 || date == 20261126) return@mapNotNull null
        if (date == 20261127) {
            val hour = Timeframe.H1.millis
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
}
