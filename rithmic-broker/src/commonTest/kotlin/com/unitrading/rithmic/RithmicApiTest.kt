package com.unitrading.rithmic

import com.unitrading.broker.HistoryReplayScheduler
import com.unitrading.broker.Timeframe
import com.unitrading.broker.diagnostics.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicApiTest {
    private suspend fun TestScope.logged(block: suspend (RequestJournal) -> Unit) {
        val previous = ApiRequestLog.journal
        val journal = RequestJournal(512, { FAKE_TIME + currentTime }, testScheduler.timeSource)
        ApiRequestLog.install(journal)
        try { block(journal) } finally { ApiRequestLog.install(previous) }
    }

    private fun TestScope.broker(server: FakeRithmicServer): RithmicBroker {
        val env = RithmicEnvironment.TEST
        return RithmicBroker(RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "secret-user", "secret-password"),
            server, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            now = { FAKE_TIME + currentTime })
    }

    @Test fun allPlantsShareOneLoginAndMatchPhysicalRequestsAcrossReconnect() = runTest {
        logged { journal ->
            val server = FakeRithmicServer().apply {
                accounts = listOf("private-A", "private-B")
                historyNow = { FAKE_TIME + currentTime }
                replayOverride = { emptyList() }
            }
            val broker = broker(server)
            broker.connect()
            broker.watchAll(listOf("MESZ6" to Timeframe.M1, "MESZ6" to Timeframe.M5))
            broker.watchOrderFlow("MESZ6")
            runCurrent()
            val witness = FAKE_TIME + 2_001
            server.plant(RithmicEnums.INFRA_TICKER).push {
                int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6")
                int32(Rf.SSBOE, (witness / 1_000).toInt()); int32(Rf.USECS, 1_000)
                double(Rf.TRADE_PRICE, 5500.0); int32(Rf.TRADE_SIZE, 2)
            }
            advanceTimeBy(16_000)
            runCurrent()
            broker.watchOrderFlow(null)
            broker.watchAll(emptyList())
            runCurrent()
            val rows = journal.snapshot().requests
            assertTrue(server.requests(Rt.REQUEST_HEARTBEAT).isNotEmpty())
            assertEquals(server.requests.filter { it.templateId != Rt.REQUEST_HEARTBEAT }.map { it.templateId },
                rows.map { it.templateId })
            assertEquals(rows.size, broker.apiUsage.value.total)
            assertTrue(rows.all { it.broker == ApiBroker.RITHMIC && it.transport == "WS" && it.status == null })
            assertEquals(setOf(ApiPlant.ORDER, ApiPlant.TICKER, ApiPlant.HISTORY, ApiPlant.PNL, ApiPlant.PROBE),
                rows.map { it.plant }.toSet())
            assertTrue(rows.all { it.group != null && it.group == rows.first().group })
            assertEquals(4, rows.count { it.route == "login" })
            assertEquals(1, rows.count { it.route == "subscribeTimeBar" && it.chart == "M1/LIVE" })
            assertTrue(setOf("subscribeQuote", "unsubscribeQuote", "subscribeDepth", "unsubscribeDepth",
                "unsubscribeTimeBar").all { name -> rows.any { it.route == name } })
            assertTrue(rows.any { it.route == "timeBarReplay" && it.chart == "SECONDS/GAP" })
            assertTrue(rows.any { it.route == "tickBarReplay" && it.chart == "TICK/GAP" })
            assertTrue(rows.any { it.source == ApiSource.GAP && it.retry })
            assertTrue(listOf("secret-", "private-", "MESZ6", "FCM1", "rithmic.com").none { it in rows.toString() })
            broker.connect()
            runCurrent()
            assertTrue(broker.apiUsage.value.total > rows.size)
            assertTrue(journal.snapshot().requests.all { it.group == rows.first().group })
            broker.disconnect()
            runCurrent()
            assertEquals(4, journal.snapshot().requests.count { it.route == "logout" && it.result == "SENT" })
            assertEquals(journal.snapshot().total, broker.apiUsage.value.total.toLong())
        }
    }

    @Test fun loginRefusalsAreRedactedAndLoginsRemainIndependent() = runTest {
        logged { journal ->
            repeat(2) {
                val server = FakeRithmicServer().apply { loginRejection = "=secret-user,secret-password\nprivate-error" }
                val b = broker(server)
                assertFailsWith<RithmicRemoteException> { b.connect() }
                b.disconnect()
                runCurrent()
                assertEquals(server.requests.size, b.apiUsage.value.total)
            }
            val rows = journal.snapshot().requests
            val logins = rows.filter { it.route == "login" }
            assertEquals(2, logins.size)
            assertNotEquals(logins.first().group, logins.last().group)
            assertTrue(logins.all { it.result == "REMOTE_REJECT" && it.rpCode == 7 })
            assertFalse("secret" in rows.toString() || "private" in rows.toString())
        }
    }

    @Test fun windowsExpireAtExactBoundariesEvenWithoutAnExportJournal() = runTest {
        val meter = RithmicApiMeter(testScheduler.timeSource)
        repeat(3) { meter.tick(sent = true) }
        advanceTimeBy(999)
        meter.tick(sent = true)
        assertEquals(RithmicApiUsage(4, 4, 4), meter.usage.value)
        advanceTimeBy(1)
        meter.tick()
        assertEquals(RithmicApiUsage(1, 4, 4), meter.usage.value)
        advanceTimeBy(59_000)
        meter.tick()
        assertEquals(RithmicApiUsage(0, 1, 4), meter.usage.value)
        advanceTimeBy(3_540_000)
        meter.tick()
        assertEquals(RithmicApiUsage(0, 0, 1), meter.usage.value)
        advanceTimeBy(999)
        meter.tick()
        assertEquals(RithmicApiUsage(), meter.usage.value)
    }

    @Test fun mergedWaitersMultipartRepliesAndStaleCommandsDoNotInflateUsage() = runTest {
        logged { journal ->
            val server = FakeRithmicServer().apply { silentTimeReplay = { true } }
            val socket = server.socket(FAKE_GATEWAY)
            val meter = RithmicApiMeter(testScheduler.timeSource)
            val plant = RithmicPlant("history", socket, backgroundScope, { FAKE_TIME }, {}, {}, HistoryReplayScheduler(), meter)
            plant.start()
            assertFailsWith<RithmicRemoteException> { plant.checkedRequest(Rt.REQUEST_MODIFY_ORDER, 300, { false }) {} }
            fun read() = async {
                plant.request(Rt.REQUEST_TIME_BAR_REPLAY) {
                    string(Rf.SYMBOL, "MESZ6"); int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); int32(Rf.BAR_PERIOD, 5)
                }
            }
            val a = read()
            val b = read()
            runCurrent()
            assertEquals(1, server.requests.size)
            assertEquals("PENDING", journal.snapshot().requests.single().result)
            advanceTimeBy(33)
            server.silentTimeReplay = null
            server.finishHeldReplays()
            runCurrent()
            assertTrue(a.await().size > 1)
            assertEquals(a.await(), b.await())
            val row = journal.snapshot().requests.single()
            assertEquals("RESPONSE", row.result)
            assertEquals(33L, row.elapsedMs)
            assertEquals(1, meter.usage.value.total)
            plant.close(logout = false)
        }
    }

    @Test fun errorsNeverLeakServerTextOrCountProtocolCodesAsHttpStatus() = runTest {
        logged { journal ->
            val inbound = Channel<ByteArray>(Channel.UNLIMITED)
            val socket = object : RithmicWireSocket {
                override suspend fun send(bytes: ByteArray) {
                    val m = unframeMessages(bytes).single()
                    when (m.templateId) {
                        Rt.REQUEST_NEW_ORDER, Rt.REQUEST_CANCEL_ORDER -> return
                        Rt.REQUEST_EXIT_POSITION -> error("private-error")
                    }
                    val empty = m.templateId == Rt.REQUEST_SEARCH_SYMBOLS
                    inbound.send(frameMessage(ProtoWriter().apply {
                        int32(Rf.TEMPLATE_ID, if (empty) Rt.RESPONSE_SEARCH_SYMBOLS else Rt.REJECT)
                        string(Rf.USER_MSG, m.userMsg()!!)
                        strings(Rf.RP_CODE, listOf(if (empty) "7" else "429", "private-error"))
                    }.toByteArray()))
                }
                override suspend fun receive() = inbound.receiveCatching().getOrNull()
                override suspend fun close() { inbound.close() }
            }
            val plant = RithmicPlant("private-plant", socket, backgroundScope, { FAKE_TIME }, {}, {})
            plant.start()
            plant.request(Rt.REQUEST_SEARCH_SYMBOLS) { string(Rf.SEARCH_TEXT, "=private-search") }
            assertFailsWith<RithmicRemoteException> { plant.request(Rt.REQUEST_MODIFY_ORDER) {} }
            assertFailsWith<RithmicRemoteException> { plant.request(Rt.REQUEST_NEW_ORDER, 100) {} }
            val cancel = launch { plant.request(Rt.REQUEST_CANCEL_ORDER) {} }
            runCurrent()
            cancel.cancelAndJoin()
            assertFailsWith<IllegalStateException> { plant.request(Rt.REQUEST_EXIT_POSITION) {} }
            val rows = journal.snapshot().requests
            assertEquals(listOf("NO_DATA", "REMOTE_REJECT", "TIMEOUT", "CANCELLED", "NETWORK"), rows.map { it.result })
            assertEquals(429, rows[1].rpCode)
            assertTrue(rows.all { it.status == null && it.plant == ApiPlant.OTHER && it.group == null })
            assertFalse("private" in rows.toString())
            plant.close(logout = false)
        }
    }
}
