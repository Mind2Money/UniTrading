package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class CapacityDiagnosticsTest {
    private val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
    private val reject = buildJsonObject { put("rejectReason", "MaxOrderQtyLimitReached") }
    private fun TestScope.broker(wire: TradovateWire): TradovateBroker {
        val login = TradovateSession(TradovateEnvironment.DEMO, "private-synthetic-test-token", null, 42, "test", 4_102_444_800_000)
        return TradovateBroker(login, wire, backgroundScope, now = { 1_798_589_000_000L + testScheduler.currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
    }
    private fun TestScope.start(output: (String) -> Unit = {}): ApiMeter =
        ApiMeter({ testScheduler.currentTime }, backgroundScope, output).also { ApiDiagnostics.install(it) }

    private fun String.counts(name: String) =
        Regex("(^| )$name=([0-9]+/[0-9]+/[0-9]+)", RegexOption.MULTILINE).find(this)?.groupValues?.get(2) ?: fail("missing $name in $this")

    @Test fun hourlyLimitAndReleaseWithDiagnostics() = runTest { checkHourlyBoundary(true) }

    @Test fun hourlyLimitAndReleaseWithoutDiagnostics() = runTest { checkHourlyBoundary(false) }

    private suspend fun TestScope.checkHourlyBoundary(diagnostics: Boolean) {
        // Reject the first quantity so every admitted search makes exactly one probe.
        val fake = MockTradovateWire().apply { capacityCheck = { reject } }
        val broker = broker(fake)
        val m = if (diagnostics) start() else null
        fun sent() = fake.requests.count { it.path == "order/dryrun" }
        try {
            broker.connect()
            val session = broker.openSession("100")
            val firstReservation = currentTime
            for (n in 1..400) {
                assertEquals(0L, session.orderCapacity(order).maximumLotsHundredths)
                assertEquals(n, sent())
                if (m != null && n == 100) {
                    val report = m.summary()
                    for (key in listOf("ENTRY", "SEARCH", "FULL", "RESERVED", "SENT", "BUSINESS_REJECT"))
                        assertTrue(report.counts(key).endsWith("/100/100"), key)
                    assertTrue(report.counts("REPEAT").endsWith("/99/99"))
                    assertEquals("", ApiDiagnostics.recentLimits())
                }
                if (m != null && n in listOf(350, 351, 399, 400)) {
                    assertContains(m.summary(), "localQuota slot=1 limit=400 used=$n remaining=${400 - n} nextReleaseMs=")
                }
            }
            suspend fun assertBlocked() {
                val before = fake.requests.size
                val blocked = session.orderCapacity(order)
                assertNull(blocked.maximumLotsHundredths)
                val quota = assertNotNull(blocked.localQuota)
                assertEquals(400, quota.used)
                assertEquals(400, quota.limit)
                assertEquals(firstReservation + 3_600_000L - currentTime, quota.nextReleaseMs)
                assertEquals("已达本地每小时数量校验上限（400次）。如需平仓，可尝试使用右上角的平仓功能。", blocked.message)
                val evidence = assertNotNull(broker.capacityEvidence(100, order))
                assertEquals(CapacityOutcome.NOT_SENT, evidence.outcome)
                assertEquals(0, evidence.sends)
                assertEquals(before, fake.requests.size)
                assertEquals(400, sent())
            }
            assertBlocked() // Search 401 must not reach the wire.
            val releaseAt = firstReservation + 3_600_000L
            if (m != null) {
                val snapshot = m.summary()
                assertContains(snapshot, "limit=400 used=400 remaining=0 nextReleaseMs=${releaseAt - currentTime}")
                assertTrue(snapshot.counts("SENT").endsWith("/400/400"))
                assertTrue(snapshot.counts("SEARCH").endsWith("/401/401"))
                assertEquals("1/1/1", snapshot.counts("LOCAL_HOURLY_LIMIT"))
                assertEquals("0/0/0", snapshot.counts("HTTP_429"))
                assertContains(ApiDiagnostics.recentLimits(), "LOCAL order/dryrun LOCAL_HOURLY_LIMIT slot=1")
                assertFalse("private-" in snapshot)
            } else assertEquals("disabled", ApiDiagnostics.summary())

            // Anchor to the first reservation, independently of the reported release time.
            advanceTimeBy(releaseAt - currentTime - 1)
            assertBlocked()
            if (m != null) assertContains(m.summary(), "used=400 remaining=0 nextReleaseMs=1")
            advanceTimeBy(1)
            if (m != null) assertContains(m.summary(), "used=399 remaining=1")
            assertEquals(0L, session.orderCapacity(order).maximumLotsHundredths)
            assertEquals(401, sent())
            if (m != null) assertContains(m.summary(), "used=400 remaining=0")
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun concurrentAccountsShareHourlyLimitAndSeparateServer429() = runTest {
        var probes = 0
        val fake = MockTradovateWire().apply {
            capacityCheck = {
                if (++probes == 400) throw TradovateRemoteException(429, "mock")
                reject
            }
        }
        val broker = broker(fake)
        val m = start()
        try {
            broker.connect()
            val sessions = listOf("100", "101").map { broker.openSession(it) }
            repeat(390) { assertEquals(0L, sessions[it % 2].orderCapacity(order).maximumLotsHundredths) }
            // Distinct tick-aligned prices keep twenty independent contenders for the last ten slots.
            val results = List(20) { n -> async {
                sessions[n % 2].orderCapacity(order.copy(kind = OrderKind.LIMIT, entryPrice = 5_500_000_000L + n * 250_000L))
            } }.awaitAll()
            assertEquals(9, results.count { it.maximumLotsHundredths == 0L })
            assertEquals(11, results.count { it.maximumLotsHundredths == null })
            val sent = fake.requests.filter { it.path == "order/dryrun" }
            assertEquals(400, sent.size)
            assertEquals(setOf(100L, 101L), sent.map { it.body!!.long("accountId") }.toSet())
            val report = m.summary()
            assertContains(report, "localQuota slot=1 limit=400 used=400 remaining=0")
            assertFalse("localQuota slot=2" in report)
            assertTrue(report.counts("RESERVED").endsWith("/400/400"))
            assertTrue(report.counts("SENT").endsWith("/400/400"))
            assertEquals("1/1/1", report.counts("HTTP_429"))
            assertEquals("10/10/10", report.counts("LOCAL_HOURLY_LIMIT"))
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun limitInTheMiddleOfConfirmationCannotApproveTheCachedQuantity() = runTest {
        val fake = MockTradovateWire().apply { capacityCheck = { reject } }
        val broker = broker(fake)
        try {
            broker.connect()
            val session = broker.openSession("100")
            repeat(399) { session.orderCapacity(order) }
            fake.capacityCheck = { buildJsonObject { put("rejectReason", "Success") } }
            val result = session.orderCapacity(order, lastKnown = 500L)
            assertNull(result.maximumLotsHundredths)
            assertContains(result.message.orEmpty(), "右上角的平仓功能")
            assertEquals(400, fake.requests.count { it.path == "order/dryrun" })
        } finally { broker.disconnect() }
    }

    @Test fun simultaneousAccountsAndFastConfirmation() = runTest {
        val fake = MockTradovateWire().apply {
            capacityCheck = { if (it.array("orders").single().long("orderQty") == 1L)
                buildJsonObject { put("rejectReason", "Success") } else reject }
        }
        val broker = broker(fake)
        val m = start()
        try {
            broker.connect()
            val sessions = listOf("100", "101").map { broker.openSession(it) }
            val results = List(20) { async { sessions[it % 2].orderCapacity(order, 100) } }.awaitAll()
            assertTrue(results.all { it.maximumLotsHundredths == 100L })
            val report = m.summary()
            assertEquals("20/20/20", report.counts("ENTRY"))
            assertEquals("18/18/18", report.counts("CAPACITY_SHARED"))
            assertEquals("2/2/2", report.counts("SEARCH"))
            assertEquals("2/2/2", report.counts("FAST_CONFIRMED"))
            assertEquals("18/18/18", report.counts("REPEAT"))
            assertEquals("0/0/0", report.counts("FULL"))
            assertContains(report, "sendsPerSearch=2.0/2.0/2.0 maxPerSearch=2/2/2")
            assertContains(report, "used=4 remaining=396")
            assertEquals(4, fake.requests.count { it.path == "order/dryrun" })
            // Preserve the original twenty independent N/N+1 confirmations and quota assertions.
            repeat(18) { assertEquals(100L, sessions[it % 2].orderCapacity(order, 100).maximumLotsHundredths) }
            val completed = m.summary()
            assertEquals("20/20/20", completed.counts("FAST_CONFIRMED"))
            assertContains(completed, "used=40 remaining=360")
            assertEquals(40, fake.requests.count { it.path == "order/dryrun" })
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun queueAndCapacityLockCancellationNeverDispatch() = runTest {
        val delegate = MockTradovateWire()
        var occupied = 0
        val wire = object : TradovateWire by delegate {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                if (path.startsWith("contract/suggest")) { occupied++; awaitCancellation() }
                return delegate.request(hosts, token, method, path, body)
            }
        }
        val broker = broker(wire)
        val m = start()
        try {
            broker.connect()
            // Complete the independent login risk read before saturating all eight
            // slots. Its later dispatch must not be confused with a leaked dryrun.
            withTimeout(3 * 300L) {
                while (delegate.requests.none { it.path.startsWith("userAccountPositionLimit/") }) delay(1)
            }
            val busy = List(8) { launch { broker.searchInstruments("X$it") } }
            advanceTimeBy(2000)
            assertEquals(8, occupied)
            val before = broker.apiUsage.value.total
            val first = launch { broker.openSession("100").orderCapacity(order) }
            runCurrent()
            val other = launch { broker.openSession("101").orderCapacity(order) }
            runCurrent()
            other.cancelAndJoin()
            first.cancelAndJoin()
            busy.forEach { it.cancelAndJoin() }
            val report = m.summary()
            for (key in listOf("RESERVED", "REST_QUEUE_CANCEL", "LOCK_CANCEL", "SEARCH_CANCEL"))
                assertEquals("1/1/1", report.counts(key), key)
            assertEquals("0/0/0", report.counts("SENT"))
            assertContains(report, "used=1 remaining=399")
            assertContains(report, "order/dryrun sent=0/0/0")
            assertEquals(before, broker.apiUsage.value.total)
            assertEquals(1, broker.apiUsage.value.dryrun)
            assertFalse(delegate.requests.any { it.path == "order/dryrun" })
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun serverRefusalSurvivesOrderCapacityFallbackAndDisabledMode() = runTest {
        val fake = MockTradovateWire().apply { capacityCheck = { throw TradovateRemoteException(429, "secret-denied") } }
        val broker = broker(fake)
        try {
            broker.connect()
            val session = broker.openSession("100")
            val disabled = session.orderCapacity(order)
            assertEquals("disabled", ApiDiagnostics.summary())
            assertFalse("右上角" in disabled.message.orEmpty())
            assertTrue(broker.apiUsage.value.cooldownMs > 0)
            advanceTimeBy(broker.apiUsage.value.cooldownMs)
            val m = start()
            fake.capacityCheck = { throw TradovateRemoteException(423, "locked") }
            session.orderCapacity(order)
            assertEquals("1/1/1", m.summary().counts("HTTP_423"))
            fake.capacityCheck = { throw TradovateRemoteException(0, "connection dropped") }
            session.orderCapacity(order)
            assertEquals("1/1/1", m.summary().counts("NETWORK"))
            fake.capacityCheck = { throw TradovateRemoteException(429, "secret-denied") }
            assertEquals(disabled, session.orderCapacity(order))
            assertEquals("1/1/1", m.summary().counts("HTTP_429"))
            assertContains(ApiDiagnostics.recentLimits(), "HTTP_429")
            assertFalse("secret-denied" in m.summary())
            // The disabled-mode request has left the rolling hour.
            assertContains(m.summary(), "used=3 remaining=397")
            assertEquals(4, fake.requests.count { it.path == "order/dryrun" })
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun rapidAccountPushesAreNotUserOrdersOrAutomaticDryruns() = runTest {
        val fake = MockTradovateWire()
        val broker = broker(fake)
        val m = start()
        try {
            fun money(amount: Int, margin: Int, pnl: Int) = buildJsonObject {
                put("totalCashValue", amount); put("netLiq", amount); put("initialMargin", margin); put("totalPnL", pnl)
            }
            fake.balanceSnapshots[100] = money(20000, 200, 12)
            fake.balanceSnapshots[101] = money(30000, 300, 22)
            broker.connect()
            val first = broker.openSession("100")
            val second = broker.openSession("101")
            val untouched = second.state.value.dailyPnl
            val connectedRequests = fake.requests.size
            fake.balanceSnapshots[100] = money(20100, 210, 13)
            repeat(100) { i ->
                fake.account.entity("position", buildJsonObject {
                    put("accountId", 100); put("id", 900); put("contractId", 200)
                    put("netPos", i % 2 + 1); put("netPrice", 5500); put("timestamp", "2026-10-28T12:35:00Z")
                })
                fake.account.entity("order", buildJsonObject {
                    put("accountId", 101); put("id", 710); put("contractId", 200)
                    put("action", "Buy"); put("ordStatus", if (i % 2 == 0) "Working" else "Filled")
                    put("timestamp", "2026-10-28T12:35:00Z")
                })
                runCurrent()
            }
            assertNull(first.state.value.dailyPnl)
            assertFalse(first.state.value.marginKnown)
            assertEquals(untouched, second.state.value.dailyPnl)
            assertTrue(second.state.value.marginKnown)
            advanceTimeBy(3000)
            val reads = fake.requests.drop(connectedRequests).filter { it.path == BALANCE_PATH }
            assertEquals(listOf(100L), reads.map { it.body?.long("accountId") })
            assertEquals(20100000000L, first.state.value.balanceMicros)
            assertEquals(210000000L, first.state.value.marginMicros)
            assertEquals(13000000L, first.state.value.dailyPnl?.totalMicros)
            assertEquals(30000000000L, second.state.value.balanceMicros)
            assertEquals(300000000L, second.state.value.marginMicros)
            assertEquals(22000000L, second.state.value.dailyPnl?.totalMicros)
            assertEquals(untouched, second.state.value.dailyPnl)
            val report = m.summary()
            assertContains(report, "CONNECT/-=2")
            assertContains(report, "ACCOUNT_EVENT/-=1")
            assertContains(report, "duplicateSources60={ACCOUNT_EVENT/-=1}")
            assertFalse(fake.requests.any { it.path.startsWith("order/") })
            assertEquals("0/0/0", report.counts("SENT"))
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun earlyReturnAndPaceCancellationStaySeparate() = runTest {
        val fake = MockTradovateWire().apply { capacityCheck = { reject } }
        val broker = broker(fake)
        val m = start()
        try {
            broker.connect()
            val session = broker.openSession("100")
            session.orderCapacity(order.copy(symbol = "unlisted"))
            session.orderCapacity(order)
            val waiting = launch { session.orderCapacity(order) }
            runCurrent()
            waiting.cancelAndJoin()
            val report = m.summary()
            assertEquals("3/3/3", report.counts("ENTRY"))
            assertEquals("2/2/2", report.counts("SEARCH"))
            assertEquals("1/1/1", report.counts("PACE_CANCEL"))
            assertEquals("1/1/1", report.counts("SEARCH_CANCEL"))
            assertEquals("1/1/1", report.counts("SENT"))
            assertEquals("1/1/1", report.counts("RESERVED"))
            assertEquals("0/0/0", report.counts("REST_QUEUE_CANCEL"))
        } finally { broker.disconnect(); ApiDiagnostics.disable() }
    }

    @Test fun periodicReportsAndWindowExpiry() = runTest {
        val logs = mutableListOf<String>()
        val m = start { logs.add(it) }
        try {
            val tag = apiTag(false, "order/dryrun", retry = true)
            val owner = Any()
            repeat(2) {
                m.entry(3)
                Attempt(m, tag, owner, "order/dryrun", null).response(200, reject)
            }
            val first = m.summary()
            assertContains(first, "duplicate60=1 retry60=2")
            assertContains(first, "top10_60=REST/order/dryrun=2")
            assertEquals("2/2/2", first.counts("BUSINESS_REJECT"))
            advanceTimeBy(59_999)
            assertTrue(logs.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, logs.size)
            assertContains(logs.single(), "PERIODIC")
            assertContains(logs.single(), "duplicate60=0 retry60=0")
            assertEquals("0/2/2", logs.single().counts("SENT"))
            advanceTimeBy(3_540_000)
            runCurrent()
            assertEquals(60, logs.size)
            assertEquals("0/0/2", m.summary().counts("SENT"))
            assertEquals("", ApiDiagnostics.recentLimits())
            ApiDiagnostics.disable()
            advanceTimeBy(61_000)
            assertEquals(60, logs.size)
        } finally { ApiDiagnostics.disable() }
    }

    @Test fun penaltyAndChartLimitAreSeparateFromHttpAndBusiness() = runTest {
        val m = start()
        try {
            val ws = apiTag(true, "md/getChart")
            Attempt(m, ws, this, "md/getChart", null).response(200, buildJsonObject {
                put("p-ticket", "redacted-value"); put("p-time", 3)
            })
            Attempt(m, ws, this, "md/getChart", null).response(429,
                buildJsonObject { put("errorText", "simultaneous chart") })
            val history = ApiDiagnostics.recentLimits()
            assertContains(history, "WS_PENALTY")
            assertContains(history, "SIMULTANEOUS_CHART")
            assertContains(history, "WS_429")
            assertFalse("redacted-value" in history)
            assertEquals("0/0/0", m.summary().counts("HTTP_429"))
        } finally { ApiDiagnostics.disable() }
    }

    @Test fun dryrunPenaltyIsNotLocalQuotaOrPermissionToReplay() = runTest {
        var calls = 0
        var time = 0L
        val wire = MockTradovateWire().apply {
            capacityCheck = {
                if (++calls == 1) {
                    time = currentTime
                    buildJsonObject { put("p-time", 5); put("p-ticket", "private-penalty") }
                } else reject
            }
        }
        val broker = broker(wire)
        try {
            broker.connect()
            val session = broker.openSession("100")
            val first = session.orderCapacity(order)
            assertNull(first.localQuota)
            assertContains(first.message.orEmpty(), "时间惩罚")
            assertFalse(first.message.orEmpty().contains("private"))
            advanceTimeBy(time + 4999 - currentTime)
            assertNull(session.orderCapacity(order).maximumLotsHundredths)
            assertEquals(1, calls)
            advanceTimeBy(1)
            assertEquals(0L, session.orderCapacity(order).maximumLotsHundredths)
            assertEquals(2, calls)
        } finally { broker.disconnect() }
    }
}
