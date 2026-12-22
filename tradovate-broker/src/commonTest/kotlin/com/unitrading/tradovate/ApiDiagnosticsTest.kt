package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ApiDiagnosticsTest {
    private val owner = Any()
    private val empty = buildJsonObject {}
    private val path = "order/placeorder"
    private fun send(m: ApiMeter, name: String, body: JsonObject = empty, status: Int = 200) {
        val tag = apiTag(false, name)
        m.start(tag, true)
        Attempt(m, tag, owner, name, body).response(status, empty)
    }

    @Test fun exactWindowsPeaksDuplicatesAndRedaction() = runTest {
        var at = 0L
        val m = ApiMeter({ at }) {}
        try {
            val param = buildJsonObject { put("order", "private-body") }
            send(m, path, param)
            at = 999
            send(m, path, param)
            assertContains(m.summary(), "sent=2/2/2")
            at = 1000
            assertContains(m.summary(), "sent=1/2/2")
            at = 60_000
            send(m, "contract/suggest?t=private-query")
            val report = m.summary()
            assertContains(report, "$path sent=0/1/2 share60=50.0%")
            assertContains(report, "peak1/60=2/2 duplicate=1")
            assertFalse("private" in report)
            at = 60_999
            send(m, path, param)
            assertContains(m.summary(), "duplicate=1")
            at = 3_600_000
            assertContains(m.summary(), "$path sent=0/0/2")
            at = 3_660_999
            assertContains(m.summary(), "REST sent=0/0/0 logical=0/0/0")
        } finally { m.close() }
    }

    @Test fun concurrentOrdersAndAccountRefresh() = runTest {
        val m = ApiMeter({ 0L }) {}
        try {
            val paths = listOf(path, "order/modifyorder", "order/cancelorder", "cashBalance/getcashbalancesnapshot")
            coroutineScope {
                repeat(16) { worker -> launch(Dispatchers.Default) {
                    val fake = MockTradovateWire()
                    repeat(100) {
                        val route = paths[it % 4]
                        val tag = apiTag(false, route)
                        m.start(tag, true)
                        fake.dispatchRest(TradovateEnvironment.DEMO.defaultHosts, "synthetic", "POST", route,
                            buildJsonObject { put("accountId", worker) }, m, tag, owner)
                    }
                    assertEquals(100, fake.requests.size)
                } }
            }
            val report = m.summary()
            assertContains(report, "lost=0 truncated=0 inFlight=0")
            assertContains(report, "REST sent=1600/1600/1600 logical=1600/1600/1600")
            for (route in paths) {
                val line = report.lineSequence().first { it.startsWith(route) }
                assertContains(line, "share60=25.0%")
                assertContains(line, "duplicate=384")
                assertContains(line, "ok/fail/timeout/cancel=400/0/0/0")
            }
        } finally { m.close() }
    }

    @Test fun sortedLimitReportsRetainNoInput() = runTest {
        var now = 0L
        val reports = mutableListOf<String>()
        val m = ApiMeter({ now }) { reports.add(it) }
        try {
            send(m, "account/list")
            now = 60_000
            repeat(5) { send(m, "order/dryrun") }
            send(m, path, status = 429)
            now += 1000
            send(m, path, status = 423)
            val tag = apiTag(true, "md/getChart")
            now += 1000
            Attempt(m, tag, owner, "md/getChart", empty).response(200, buildJsonObject {
                put("p-ticket", "private-ticket"); put("p-time", 2); put("p-captcha", true)
            })
            now += 1000
            Attempt(m, tag, owner, "md/getChart", empty).response(200,
                buildJsonObject { put("errorText", "private-user simultaneous chart requests") })
            val report = m.summary()
            assertEquals(4, reports.size)
            assertTrue(reports.first().indexOf("order/dryrun sent") < reports.first().indexOf("$path sent"))
            assertContains(reports.first(), "account/list sent=0/0/1")
            assertContains(reports[0], "status=429")
            assertContains(reports[1], "status=423")
            assertContains(reports[2], "ticket=true, seconds=2.0, captcha=true")
            assertContains(report, "simultaneous-chart")
            assertContains(report, "WS sent=1/2/2")
            assertFalse("private" in reports.joinToString())
            assertNotNull(penalty(400, null, "Too many requests"))
        } finally { m.close() }
    }

    @Test fun transportDispatchSurvives429And423AndPreservesExceptions() = runTest {
        val m = ApiMeter({ 0L }) {}
        val wire = MockTradovateWire()
        try {
            val tag = apiTag(false, path)
            for (code in listOf(429, 423)) {
                val refusal = TradovateRemoteException(code, "private-user")
                wire.onOrder = { _, _ -> throw refusal }
                m.start(tag, true)
                val error = assertFailsWith<TradovateRemoteException> {
                    wire.dispatchRest(TradovateEnvironment.DEMO.defaultHosts, "private-token", "POST", path, empty, m, tag, owner)
                }
                assertSame(refusal, error)
            }
            val reports = m.summary(limitsOnly = true)
            assertContains(reports, "status=429")
            assertContains(reports, "status=423")
            assertContains(reports, "ok/fail/timeout/cancel=0/2/0/0")
            assertFalse("private" in reports)
        } finally { m.close() }
    }

    @Test fun rapidChartSwitchingAndSubscriptions() = runTest {
        val wire = MockTradovateWire()
        val socket = TradovateSocket(wire.market, backgroundScope, {}, {})
        ApiDiagnostics.install(ApiMeter({ 0L }) {})
        try {
            socket.authorize("private-secret")
            val frames = listOf(Timeframe.M1, Timeframe.M5, Timeframe.D1, Timeframe.ofSeconds(5))
            repeat(80) { i ->
                val symbol = "private-${i % 3}"
                val quote = buildJsonObject { put("symbol", symbol) }
                socket.request("md/subscribequote", quote)
                socket.request("md/getChart", buildJsonObject {
                    put("symbol", symbol)
                    put("chartDescription", chartDescription(frames[i % 4]))
                })
                socket.request("md/unsubscribequote", quote)
                for (id in 12..13) socket.request("md/cancelChart", buildJsonObject { put("subscriptionId", id) })
            }
            socket.request("md/getChart", rangeChartRequest(RangeSeries("private-range", 4), 10))
            socket.request("md/subscribeDOM", buildJsonObject { put("symbol", "private-dom") })
            val report = ApiDiagnostics.summary()
            assertContains(report, "active=3")
            assertContains(report, "md/getChart sent=81/81/81")
            for (f in listOf("M1", "OTHER_MINUTES", "DAILY", "SECONDS")) assertContains(report, "$f/HISTORY=20")
            assertContains(report, "RANGE/HISTORY=1")
            assertFalse("private" in report)
            socket.close()
            assertContains(ApiDiagnostics.summary(), "active=0")
        } finally { ApiDiagnostics.disable() }
    }

    @Test fun timeoutsCancellationAndFailedSendBalance() = runTest {
        val wire = MockTradovateWire()
        val socket = TradovateSocket(object : TradovateWireSocket by wire.market {
            override suspend fun send(text: String) {
                if (text.startsWith("authorize")) wire.market.send(text)
                if (text.startsWith("md/subscribeDOM")) error("offline")
            }
        }, backgroundScope, {}, {})
        ApiDiagnostics.enable {}
        try {
            socket.authorize("unused")
            val jobs = List(4) { async { runCatching { socket.request("md/getChart", empty) } } }
            runCurrent()
            jobs.first().cancelAndJoin()
            advanceTimeBy(15_001)
            assertFails { socket.request("md/subscribeDOM", empty) }
            val report = ApiDiagnostics.summary()
            assertContains(report, "inFlight=0 peakInFlight=4")
            assertContains(report, "ok/fail/timeout/cancel=0/0/3/1")
            assertContains(report, "ok/fail/timeout/cancel=0/1/0/0")
        } finally { socket.close(); ApiDiagnostics.disable() }
    }

    @Test fun oneCapacitySearchCanDispatchManyDryRuns() = runTest {
        val fake = MockTradovateWire()
        fake.capacityCheck = { request ->
            val size = request.array("orders").single().long("orderQty")!!
            buildJsonObject { put("rejectReason", if (size <= 10L) "Success" else "MaxOrderQtyLimitReached") }
        }
        val session = TradovateSession(TradovateEnvironment.DEMO, "private-synthetic-test-token", null, 42, "test", 4_102_444_800_000)
        val broker = TradovateBroker(session, fake, backgroundScope, now = { 1_798_589_000_000L },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        ApiDiagnostics.install(ApiMeter({ 0L }) {})
        try {
            broker.connect()
            broker.refreshDailyPnl("100")
            val capacity = broker.openSession("100").orderCapacity(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
            assertEquals(1000L, capacity.maximumLotsHundredths)
            val n = fake.requests.count { it.path == "order/dryrun" }
            assertEquals(10, n)
            val report = ApiDiagnostics.summary()
            assertContains(report, "CAPACITY_SEARCH=1")
            assertContains(report, "RISK/-=1")
            assertContains(report, "order/dryrun sent=$n/$n/$n")
            assertFalse(fake.requests.any { it.path.startsWith("order/place") })
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun disableAndRepeatedLimitBurstsAreBounded() = runTest {
        assertEquals("disabled", ApiDiagnostics.summary())
        val m = ApiMeter({ 0L }) { error("broken output") }
        try {
            repeat(12) { send(m, path, status = 429) }
            assertEquals(8, m.summary(true).lineSequence().count { it.startsWith("Tradovate ") })
            assertContains(m.summary(), "limits=12")
            val a = buildJsonObject { put("a", 1); put("b", 2) }
            val b = buildJsonObject { put("b", 2); put("a", 1); put("p-ticket", "ignored") }
            assertEquals(fingerprint(owner, path, a), fingerprint(owner, path, b))
        } finally { m.close() }
    }

    @Test fun brokerChartRetryAndAccountRequestsMatchMockWire() = runTest {
        val fake = MockTradovateWire()
        var charts = 0
        val wire = object : TradovateWire by fake {
            override suspend fun socket(url: String): TradovateWireSocket {
                val socket = fake.socket(url)
                return object : TradovateWireSocket by socket {
                    override suspend fun send(text: String) {
                        if (text.startsWith("md/getChart") && charts++ < 2) {
                            val id = text.split('\n')[1]
                            val data = if (charts == 1) """{"errorText":"simultaneous chart"}"""
                                else """{"p-ticket":"private-ticket","p-time":1}"""
                            fake.market.queue.send("""a[{"i":$id,"s":200,"d":$data}]""")
                        } else socket.send(text)
                    }
                }
            }
        }
        val session = TradovateSession(TradovateEnvironment.DEMO, "private-synthetic-test-token", null, 42, "test", 4_102_444_800_000)
        val broker = TradovateBroker(session, wire, backgroundScope, now = { 1_798_589_000_000L },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        ApiDiagnostics.install(ApiMeter({ 0L }) {})
        try {
            broker.connect()
            broker.watch("MESZ6", Timeframe.M1)
            advanceTimeBy(4000)
            val report = ApiDiagnostics.summary()
            val line = report.lineSequence().first { it.startsWith("md/getChart ") }
            assertEquals(3, charts)
            assertContains(line, "sent=3/3/3")
            assertContains(line, "logical=1/1/1")
            assertContains(line, "duplicate=2 retry=2")
            assertContains(line, "RETRY/MARKET/M1/LIVE_HISTORY=2")
            assertContains(line, "limits=2")
            assertContains(report, "REST sent=${fake.requests.size}/")
            assertContains(report, "cashBalance/getcashbalancesnapshot sent=2/")
            assertFalse("private" in report)
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }
}
