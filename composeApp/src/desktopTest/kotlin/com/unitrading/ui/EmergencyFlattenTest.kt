package com.unitrading.ui

import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.tradovate.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class EmergencyFlattenTest {
    @Test fun countdownHasNoEarlyReleaseAndStopsAtZero() = runTest {
        val timer = CapacityCountdown(CapacityQuota(400, 400, 756000), testScheduler.timeSource)
        val job = launch { timer.run() }
        assertEquals(756L, timer.seconds)
        assertTrue(timer.text().contains("12 分 36 秒"))
        assertFalse(englishLabel(timer.text()).contains(Regex("[一-鿿]")), englishLabel(timer.text()))
        advanceTimeBy(755999)
        assertEquals(1L, timer.seconds)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(0L, timer.seconds)
        assertTrue(timer.text().contains("首个"))
        assertFalse(englishLabel(PROTECTION_WARNING).contains(Regex("[一-鿿]")), englishLabel(PROTECTION_WARNING))
    }

    @Test fun serverErrorsDoNotImplyExecutionOrExposeResponseText() = runTest {
        for ((mode, expected) in mapOf("429" to "429", "423" to "423", "503" to "HTTP", "failureReason" to "拒绝",
            "errorText" to "未知", "p-ticket" to "惩罚", "p-time" to "惩罚", "timeout" to "未知",
            "empty" to "未知", "missing" to "未知", "accepted" to "等待", "partial" to "部分完成",
            "socket" to "断开", "stopLost" to "拒绝", "orphan" to "撤单未确认")) {
            val result = exercise(mode)
            assertTrue(result.checkProtection && !result.confirmed, mode)
            assertTrue(result.note.orEmpty().contains(expected), "$mode ${result.note}")
            assertFalse(result.note.orEmpty().contains("secret"))
            val translated = englishLabel(result.note.orEmpty())
            assertFalse(translated.contains(Regex("[一-鿿]")), translated)
        }
    }

    @Test fun wsConfirmationAndOverlappingWindows() = runTest {
        for (mode in listOf("delayed", "emptyClosed", "missingClosed", "overlap", "switch")) {
            assertTrue(exercise(mode).confirmed, mode)
        }
    }

    @Test fun authorizationChangedWhileWaitingDoesNotWrite() = runTest {
        for (mode in listOf("removed", "readonly", "revoked")) assertFalse(exercise(mode).confirmed, mode)
    }

    @Test fun savedAutomaticCloseCannotRaceAnExplicitManualClose() = runTest {
        assertTrue(exercise("monitorFirst").confirmed)
        assertTrue(exercise("manual").confirmed)
    }

    @Test fun twoReviewedAccountsAreProcessedSequentiallyWithIndependentResults() = runTest {
        assertTrue(exercise("mixed").confirmed)
        assertFalse(exercise("throttled").confirmed)
    }

    @Test fun interruptedManualAttemptIsNotReplayedOrForgotten() = runTest {
        assertFalse(exercise("interrupted").confirmed)
    }

    @Test fun mixedReceiptShowsProtectionAndSeparateSkippedTotal() {
        lateinit var good: FlattenOutcome
        lateinit var bad: FlattenOutcome
        runTest {
            good = exercise("delayed")
            bad = exercise("429")
        }
        runDesktopComposeUiTest(width = 450, height = 850) {
            setContent {
                FlattenResults(listOf(good, bad), listOf(good.target to FlattenSkip.READ_ONLY)) {}
            }
            onNodeWithTag("flatten-protection-warning").assertIsDisplayed()
            onNodeWithTag("flatten-result-counts").assertTextContains("子账户总数 3 · 未确认或失败 1 · 跳过 1")
            onNodeWithText("HTTP 429", substring = true).assertExists()
            onNodeWithText("只读，跳过", substring = true).assertExists()
        }
    }

    private suspend fun TestScope.exercise(mode: String): FlattenOutcome = coroutineScope {
        val fake = MockTradovateWire()
        fun position(q: Int) = buildJsonObject {
            put("id", 900); put("accountId", 100); put("contractId", 200)
            put("netPos", q); put("netPrice", 5500); put("timestamp", "2026-10-28T12:35:00Z")
        }
        fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
        suspend fun stop(status: String) {
            fake.account.entity("order", obj("""{"id":710,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"$status","timestamp":"2026-10-28T12:35:00Z"}"""))
            if (status == "Working") fake.account.entity("orderVersion", obj("""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Stop","stopPrice":5400}"""))
        }
        fake.snapshot = JsonObject(fake.snapshot + ("positions" to JsonArray(listOf(position(2)))))
        val legacy = mode == "monitorFirst" || mode == "manual"
        if (legacy) {
            val cash = obj("""{"id":1,"accountId":100,"currencyId":1,"amount":25000,"tradeDate":{"year":2026,"month":12,"day":30}}""")
            fake.snapshot = JsonObject(fake.snapshot + ("cashBalances" to JsonArray(listOf(cash))))
            fake.balanceSnapshots[100L] = obj("""{"totalCashValue":25000,"totalPnL":500,"netLiq":25000,"initialMargin":0}""")
        }
        val readOnly = obj("""{"id":100,"name":"Demo account","userId":42,"readonly":true}""")
        if (mode == "readonly") fake.snapshot = JsonObject(fake.snapshot + ("accounts" to JsonArray(listOf(readOnly))))
        if (mode == "mixed" || mode == "throttled") {
            val other = JsonObject(position(1) + mapOf("accountId" to JsonPrimitive(101), "id" to JsonPrimitive(901)))
            fake.snapshot = JsonObject(fake.snapshot + ("positions" to JsonArray(listOf(position(2), other))))
        }
        var closes = 0
        var cancels = 0
        val wire = object : TradovateWire by fake {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                if (!path.startsWith("order/")) return fake.request(hosts, token, method, path, body)
                if (path == "order/cancelorder") {
                    assertEquals("orphan", mode)
                    cancels++
                    return obj("""{"orderId":710}""")
                }
                assertEquals("order/liquidateposition", path)
                val account = body!!.getValue("accountId").jsonPrimitive.long
                if (mode == "mixed" && closes == 1) {
                    assertEquals(101L, account)
                    closes++
                    throw TradovateRemoteException(429, "secret")
                }
                assertEquals(100L, account)
                closes++
                when (mode) {
                    "throttled" -> throw TradovateRemoteException(429, "secret")
                    "429", "423", "503" -> throw TradovateRemoteException(mode.toInt(), "secret")
                    "interrupted" -> awaitCancellation()
                    "timeout" -> throw java.net.SocketTimeoutException()
                    "socket" -> fake.account.queue.close()
                    "failureReason", "errorText", "p-ticket", "p-time" -> return buildJsonObject {
                        if (mode == "p-time") put(mode, 15) else put(mode, "secret")
                    }
                    "stopLost" -> {
                        stop("Canceled")
                        delay(100)
                        return obj("""{"failureReason":"Unauthorized"}""")
                    }
                    "partial" -> fake.account.entity("position", position(1))
                    "empty" -> return obj("{}")
                    "missing" -> return obj("""{"failureReason":"Success"}""")
                    "accepted" -> Unit
                    else -> {
                        backgroundScope.launch { delay(800); fake.account.entity("position", position(0)) }
                        if (mode == "emptyClosed") return obj("{}")
                        if (mode == "missingClosed") return obj("""{"failureReason":"Success"}""")
                    }
                }
                return obj("""{"orderId":700}""")
            }
        }
        val worker = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO,"synthetic-emergency-test-token",null,42,"test",4102444800000),
            wire, worker, now = { 1798589000000L + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        try {
            broker.connect()
            val session = broker.openSession("100")
            if (mode == "stopLost" || mode == "orphan") stop("Working")
            advanceTimeBy(500)
            if (mode == "stopLost" || mode == "orphan") assertEquals(1, session.state.value.orders.size)
            val clock = object : kotlin.time.Clock {
                override fun now() = kotlin.time.Instant.fromEpochMilliseconds(1798589000000L + currentTime)
            }
            val store = MemorySnapshotStore()
            if (legacy) store.write("account-risk-v1", """{"${broker.descriptor.id}":{"100":{
                "limits":{"profit":300000000,"action":"FLATTEN"},
                "trigger":{"day":"2026-12-30","pnl":500000000,"flattenStatus":"WAITING"}}}}""")
            val risk = AccountRiskController(store, clock, StandardTestDispatcher(testScheduler))
            val registry = BrokerRegistry(listOf(broker))
            val targets = listOf(FlattenTarget(broker, session.account))
            suspend fun flatten() = risk.flattenAccounts(registry, targets).single()
            val mutex = broker.javaClass.getDeclaredField("commandLock").apply { isAccessible=true }.get(broker) as kotlinx.coroutines.sync.Mutex
            if (mode == "mixed" || mode == "throttled") {
                val reviewed = targets + FlattenTarget(broker, broker.openSession("101").account)
                val receipts = risk.flattenAccounts(registry, reviewed)
                if (mode == "throttled") {
                    assertTrue(receipts.all { !it.confirmed && it.checkProtection })
                    assertContains(receipts.last().note.orEmpty(), "未发送指令")
                    assertEquals(1, closes)
                    return@coroutineScope receipts.first()
                }
                assertEquals(listOf(true, false), receipts.map { it.confirmed })
                assertTrue(receipts.last().checkProtection)
                assertContains(receipts.last().note.orEmpty(), "429")
                assertEquals(2, closes)
                return@coroutineScope receipts.first()
            }
            if (mode == "removed" || mode == "revoked") mutex.lock()
            var monitor: Job? = null
            if (legacy) {
                assertNotNull(session.state.value.dailyPnl?.tradingDay)
                assertFalse(risk.storageUnreadable.value)
                assertNull(risk.lockingTrigger(broker, session))
                assertNotNull(risk.configure(broker, "100", RiskLimits(200_000_000, 300_000_000, RiskAction.FLATTEN)))
                if (mode == "monitorFirst") {
                    monitor = backgroundScope.launch { risk.monitor(registry) }
                    advanceTimeBy(300)
                    runCurrent()
                    assertEquals(0, closes)
                    assertEquals(1, session.state.value.positions.size)
                }
            }
            val task = async { flatten() }
            runCurrent()
            when (mode) {
                "interrupted" -> {
                    advanceTimeBy(500)
                    assertEquals(1, closes)
                    task.cancelAndJoin()
                    val failure = risk.unreadFailures.value.single()
                    assertTrue(failure.interrupted && failure.manual)
                    val result = flatten()
                    assertEquals(1, closes)
                    return@coroutineScope result
                }
                "manual" -> monitor = backgroundScope.launch { risk.monitor(registry) }
                "revoked" -> {
                    fake.account.entity("account", readOnly)
                    runCurrent()
                    assertTrue(broker.catalog.value.accounts.first { it.id == "100" }.readOnly)
                    mutex.unlock()
                }
                "removed" -> { registry.unregister(broker.descriptor.id); mutex.unlock() }
                "switch" -> broker.openSession("101")
                "overlap" -> List(10) { async { flatten() } }.awaitAll().forEach { assertFalse(it.confirmed) }
            }
            val outcome = task.await()
            if (legacy) {
                advanceTimeBy(3000)
                monitor!!.cancelAndJoin()
                assertTrue(session.state.value.positions.isEmpty())
            }
            if (mode == "timeout" || mode == "p-time" || mode == "accepted") assertFalse(flatten().confirmed)
            if (mode == "overlap") assertTrue(flatten().confirmed)
            if (mode == "stopLost") assertTrue(session.state.value.orders.isEmpty() && session.state.value.positions.isNotEmpty())
            if (mode == "orphan") assertTrue(session.state.value.positions.isEmpty() && session.state.value.orders.isNotEmpty())
            assertEquals(if (mode in listOf("removed", "readonly", "revoked")) 0 else 1, closes, mode)
            assertEquals(if (mode == "orphan") 1 else 0, cancels, mode)
            outcome
        } finally { broker.disconnect(); runCurrent(); worker.cancel() }
    }
}
