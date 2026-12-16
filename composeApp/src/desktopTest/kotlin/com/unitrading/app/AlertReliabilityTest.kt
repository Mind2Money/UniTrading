package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.ui.OfflineOrderBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AlertReliabilityTest {
    private val feed = OfflineOrderBroker()
    private val store = MemorySnapshotStore()
    private val player = object : TradeSoundPlayer { override suspend fun play(resourcePath: String) {} }
    private val settings = AlertDestinations(webhook = "https://example.org/hidden", webhookToken = "test-key")
    private val rule = AlertRule("watch", feed.descriptor.id, feed.spec.symbol, 2, 25, Timeframe.M1,
        "Breakout", AlertCondition.UP, 550100, channels = setOf(AlertChannel.POPUP, AlertChannel.WEBHOOK))
    private val system = mutableListOf<String>()
    private val vault = object : CredentialStore {
        var data: String? = null
        override suspend fun read() = data
        override suspend fun write(value: String) { data = value }
        override suspend fun clear() { data = null }
    }
    private val platform = AlertPlatform(vault, { _, _, _ -> null }, false) { _, text -> system += text; true }
    // Run the memory store on the same scheduler. Real IO lets virtual watchdog time
    // advance by minutes while a single local write is waiting for its thread.
    private fun TestScope.controller(post: AlertPost? = null) = AlertController(
        store, platform, { null }, { currentTime }, post, StandardTestDispatcher(testScheduler))
    private fun quote(n: Int, price: Long) = Quote(price, price + 25, feed.time + n)
    private fun tick(n: Int, price: Long) {
        feed.market.value = MarketSnapshot(mapOf(rule.symbol to quote(n, price)))
    }
    @Test fun networkFailureBeforeConnectionIsDifferentFromALostResponse() {
        assertTrue(java.net.UnknownHostException().failedBeforeAlertPost())
        assertTrue(java.net.NoRouteToHostException().failedBeforeAlertPost())
        assertTrue(java.net.ConnectException().failedBeforeAlertPost())
        assertFalse(java.net.SocketTimeoutException().failedBeforeAlertPost())
        assertFalse(javax.net.ssl.SSLHandshakeException("test").failedBeforeAlertPost())
    }
    private suspend fun TestScope.start(controller: AlertController, source: BrokerPlugin = feed): Job {
        val job = backgroundScope.launch { controller.run(BrokerRegistry(listOf(source)), player) }
        controller.status.first { it[rule.id] == "监控中" }
        return job
    }
    private suspend fun AlertController.waitFor(status: String, id: String = rule.id): AlertRecord =
        book.first { book -> book.history.any { it.ruleId == id && it.results[AlertChannel.WEBHOOK] == status } }
            .history.single { it.ruleId == id }

    @Test fun retryKeepsTheTriggerIdentityAndDoesNotBlockLaterMessagesOrReplayOtherChannels() = runTest {
        val calls = mutableListOf<String>()
        val desk = controller(AlertPost { _, _, body, _ ->
            calls += body
            if (calls.size == 1) throw RetryAlert(7_000L)
            true
        })
        assertTrue(desk.setDestinations(settings))
        desk.save(rule.copy(channels = rule.channels + AlertChannel.SYSTEM))
        desk.save(rule.copy(id = "second", price = 550300))
        val job = start(desk)
        tick(1, 550125)
        val first = desk.waitFor("等待重试")
        runCurrent()
        tick(2, 550325)
        desk.waitFor("已发送", "second")
        advanceTimeBy(6_999)
        assertEquals(2, calls.size)
        advanceTimeBy(2)
        val sent = desk.waitFor("已发送")
        assertEquals(2, sent.attempts[AlertChannel.WEBHOOK])
        assertEquals(1, sent.attempts[AlertChannel.SYSTEM])
        assertEquals(listOf(first.message), system)
        assertEquals(first.id, sent.id)
        assertEquals(calls.first(), calls.last())
        assertEquals(3, calls.size)
        assertEquals(2, desk.book.value.history.size)
        assertFalse(desk.book.value.rules.any { it.enabled })
        assertNull(desk.deliveryFailure.value)
        assertFalse(store.read("local-alerts-v1").orEmpty().contains("test-key"))
        job.cancelAndJoin()
    }

    @Test fun temporaryFailuresStopAfterTwoRetriesAndTestMessagesNeverRetry() = runTest {
        val calls = mutableListOf<Long>()
        val desk = controller(AlertPost { _, _, _, _ ->
            calls += currentTime
            throw RetryAlert()
        })
        assertTrue(desk.setDestinations(settings))
        assertEquals("发送失败", desk.test(AlertChannel.WEBHOOK, settings))
        desk.save(rule)
        val job = start(desk)
        tick(1, 550125)
        desk.waitFor("等待重试")
        runCurrent()
        advanceTimeBy(2_001)
        desk.book.first { it.history.single().attempts[AlertChannel.WEBHOOK] == 2 }
        runCurrent()
        advanceTimeBy(8_001)
        val sent = desk.waitFor("发送失败")
        assertEquals(3, sent.attempts[AlertChannel.WEBHOOK])
        assertEquals("已发送", sent.results[AlertChannel.POPUP])
        assertEquals(sent.id, desk.deliveryFailure.first { it != null }?.id)
        advanceTimeBy(70_000)
        assertEquals(listOf(0L, 0L, 2_000L, 10_000L), calls)
        job.cancelAndJoin()
    }

    @Test fun settingsChangesAndRestartsNeverRedirectPendingMessages() = runTest {
        var calls = 0
        val desk = controller(AlertPost { _, _, _, _ ->
            calls++
            throw RetryAlert()
        })
        desk.setDestinations(settings)
        desk.save(rule)
        val job = start(desk)
        tick(1, 550125)
        desk.waitFor("等待重试")
        runCurrent()
        val copy = AlertController(store, platform, { null })
        assertEquals("发送中断", copy.book.value.history.single().results[AlertChannel.WEBHOOK])
        desk.setDestinations(AlertDestinations(webhook = "https://other.example.org/new"))
        advanceTimeBy(3_000)
        desk.waitFor("渠道设置已更改")
        assertEquals(1, calls)
        job.cancelAndJoin()
    }

    @Test fun uncertainResponsesAndOldDeliveriesDoNotGetAnotherAttempt() = runTest {
        var calls = 0
        val desk = controller(AlertPost { _, _, _, _ ->
            if (++calls == 1) throw AlertUnconfirmed() else throw RetryAlert(60_000L)
        })
        desk.setDestinations(settings)
        desk.save(rule)
        desk.save(rule.copy(id = "second", price = 550300))
        val job = start(desk)
        tick(1, 550125)
        desk.waitFor("发送结果未知")
        tick(2, 550325)
        desk.waitFor("已超过发送时限", "second")
        advanceTimeBy(120_000)
        assertEquals(2, calls)
        job.cancelAndJoin()
    }

    @Test fun quoteSocketDisconnectsWhileTheAccountStaysOnlineAndOnlyAFreshBaselineRestoresIt() = runTest {
        val ticks = QuoteEvents().apply { connected(true) }
        val source = object : BrokerPlugin by feed {
            override val quoteConnection = ticks.connection
            override val quoteEvents = ticks.events
        }
        val desk = controller()
        desk.save(rule.copy(channels = setOf(AlertChannel.SYSTEM), frequency = AlertFrequency.EVERY))
        val job = start(desk, source)
        ticks.connected(false)
        runCurrent()
        assertTrue(feed.market.value.connected)
        assertEquals("行情已断开", desk.status.value[rule.id])
        advanceTimeBy(10_000)
        assertTrue(system.isEmpty())
        advanceTimeBy(60_000)
        assertEquals(1, system.size)
        assertContains(system.single(), "行情已断开")
        ticks.connected(true)
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals(1, system.size)
        fun publish(n: Int, p: Long) = ticks.publish(rule.symbol, quote(n, p), feed.time + n, trade = false, book = true)
        publish(1, 550125)
        advanceTimeBy(6_000)
        assertTrue(desk.book.value.history.isEmpty())
        assertEquals(2, system.size)
        assertContains(system.last(), "监控已恢复")
        publish(2, 550000)
        publish(3, 550125)
        desk.book.first { it.history.singleOrNull()?.results?.get(AlertChannel.SYSTEM) == "已发送" }
        assertEquals(3, system.size)
        assertEquals(feed.time + 3, desk.book.value.history.single().time)
        assertTrue(feed.placed.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun staleSnapshotAfterReconnectCannotCreateAPhantomCrossing() = runTest {
        val desk = controller()
        desk.save(rule)
        val initial = feed.market.value
        desk.inspect(feed, initial)
        desk.inspect(feed, initial.copy(connected = false))
        desk.inspect(feed, initial.copy(revision = 2))
        desk.inspect(feed, MarketSnapshot(mapOf(rule.symbol to quote(1, 550125))))
        assertTrue(desk.book.value.history.isEmpty())
        assertEquals("监控中", desk.status.value[rule.id])
    }
}
