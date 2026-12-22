package com.unitrading.tradovate

import com.unitrading.broker.Timeframe
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ApiRequestLogTest {
    @Test fun brokerHandoffsMatchMockWithoutHeartbeatsOrPushes() = runTest {
        val old = ApiRequestLog.journal
        val log = RequestJournal(512, { currentTime }, testScheduler.timeSource)
        ApiRequestLog.install(log)
        val wire = MockTradovateWire()
        val worker = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-private-credential", null,
            42, "private-name", 4102444800000), wire, worker, now = { 1798589000000L + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        try {
            val q = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
            q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q, testScheduler.timeSource)
            broker.connect()
            broker.watch("MESZ6", Timeframe.M5)
            advanceTimeBy(6000)
            runCurrent()
            val rows = log.snapshot().requests
            val rest = wire.requests.map { safeRoute(it.path) }
            val ws = wire.market.sent + wire.account.sent
            assertTrue(rest.isNotEmpty() && "md/getChart" in ws)
            assertEquals(rest.sorted(), rows.filter { it.transport == "REST" }.map { it.route }.sorted())
            assertEquals(ws.sorted(), rows.filter { it.transport == "WS" }.map { it.route }.sorted())
            assertEquals(broker.apiUsage.value.total, rows.size)
            assertEquals(1,rows.map { it.group }.distinct().size)
            assertTrue(rows.none { "private" in it.toString() || "MESZ6" in it.toString() })
            println("Wire verification REST=${rest.size} WS=${ws.size} log=${rows.size}")
        } finally {
            ApiRequestLog.install(old)
            broker.disconnect()
            worker.cancel()
        }
    }

    @Test fun cancellationLateResultsAndCapacity() = runTest {
        val log = RequestJournal(2, { currentTime }, testScheduler.timeSource)
        val tag = apiTag(true, "md/getChart")
        val late = log.start(tag, null)
        val done = log.start(tag, null)
        advanceTimeBy(33)
        done(200,"RESPONSE")
        done(500,"NETWORK")
        log.start(tag, null)
        late(403,"REMOTE_REJECT")
        val snapshot = log.snapshot()
        assertEquals(3L,snapshot.total)
        assertEquals(listOf(2L,3L),snapshot.requests.map { it.number })
        assertEquals(33L,snapshot.requests.first().elapsedMs)
        assertEquals(listOf("RESPONSE","PENDING"),snapshot.requests.map { it.result })
    }

    @Test fun redactsTokensTracksPenaltiesAndSeparatesGroups() = runTest {
        val old = ApiRequestLog.journal
        val log = RequestJournal(30)
        ApiRequestLog.install(log)
        try {
            val a = ApiBudget { 0L }
            val b = ApiBudget { 0L }
            val body = buildJsonObject { put("p-ticket","private-value"); put("p-time",0.75); put("orderId","private-id") }
            val wire = MockTradovateWire()
            val first = Attempt(null, apiTag(true, "md/getChart", ApiSource.MATCH), wire, "private-url", body,a)
            first.response(200,body)
            first.failure(CancellationException())
            Attempt(null,apiTag(false,"fillFee/deps?masterid=private", retry=true),wire,"private",body,b)
                .failure(TradovateRemoteException(429,"private"))
            Attempt(null,apiTag(true, "private/secret"),wire,"private",body,a).failure(CancellationException())
            val rows = log.snapshot().requests
            assertEquals(listOf("WS_PENALTY","HTTP_429","CANCELLED"),rows.map { it.result })
            assertTrue(rows[1].retry)
            assertNotEquals(rows[0].group, rows[1].group)
            assertEquals(rows[0].group, rows[2].group)
            assertFalse(rows.toString().contains("private"))
            assertEquals("other",rows[2].route)
        } finally { ApiRequestLog.install(old) }
    }
}
