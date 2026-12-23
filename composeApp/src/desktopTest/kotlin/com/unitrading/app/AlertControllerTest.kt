package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.drawing.*
import com.unitrading.ui.OfflineOrderBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

class AlertControllerTest {
    private val feed = OfflineOrderBroker()
    private val store = MemorySnapshotStore()
    private val rule = AlertRule("watch", feed.descriptor.id, "TESTZ6", 2, 25, Timeframe.M1, "Breakout",
        AlertCondition.UP, 550100, channels = setOf(AlertChannel.POPUP))
    private val vault = object : CredentialStore {
        var value: String? = null
        override suspend fun read() = value
        override suspend fun write(value: String) { this.value = value }
        override suspend fun clear() { value = null }
    }
    private val player = object : TradeSoundPlayer {
        override suspend fun play(resourcePath: String) {}
    }
    private fun market(price: Long, offset: Int, connected: Boolean = true) = MarketSnapshot(
        mapOf(rule.symbol to Quote(price, price + 25, feed.time + offset)), connected = connected)

    @Test fun hidingOneRuleDoesNotResetItsTriggerOrHideAnotherRuleOnTheSameInstrument() = runBlocking {
        val desk = AlertController(store, null, { null })
        val other = rule.copy(id = "other", price = 551000)
        assertTrue(desk.save(rule))
        assertTrue(desk.save(other))
        desk.inspect(feed, market(550000, 0))
        val before = desk.book.value.rules
        assertTrue(desk.toggleChartVisibility(rule.id))
        assertEquals(before, desk.book.value.rules)
        assertEquals(setOf(rule.id), desk.book.value.hiddenChartIds)
        desk.inspect(feed, market(550125, 1))
        assertEquals(rule.id, desk.book.value.history.single().ruleId)
        val again = AlertController(store, null, { null })
        assertEquals(setOf(rule.id), again.book.value.hiddenChartIds)
        assertTrue(again.toggleChartVisibility(other.id))
        assertTrue(again.toggleChartVisibility(rule.id))
        assertEquals(setOf(other.id), again.book.value.hiddenChartIds)
        assertTrue(again.delete(other.id))
        assertTrue(again.book.value.hiddenChartIds.isEmpty())
        assertFalse(again.toggleChartVisibility("missing"))
    }

    @Test fun onlyOneNewRuleCanTakeTheLastSlotAndExistingRulesStayEditable() = runBlocking {
        val desk = AlertController(store, null, { null })
        repeat(29) { assertTrue(desk.save(rule.copy(id = "saved-$it", enabled = false))) }
        assertTrue(desk.saveTemplate(rule))
        val candidates = listOf(rule, rule.fresh(), desk.book.value.templates.single().rule.fresh())
        val results = candidates.map { async { desk.save(it) } }.awaitAll()
        assertEquals(1, results.count { it })
        val restored = AlertController(store, null, { null })
        assertEquals(30, restored.book.value.rules.size)
        val existing = restored.book.value.rules.first()
        assertTrue(restored.pause(existing.id))
        assertFalse(restored.save(existing.fresh()))
        assertTrue(restored.save(existing.copy(name = "Edited")))
        assertEquals("Edited", restored.book.value.rules.first().name)
        assertTrue(restored.delete("saved-0"))
        assertTrue(restored.save(existing.fresh()))
        assertEquals(30, restored.book.value.rules.size)
        assertNull(restored.storageError.value)
    }

    @Test fun persistsOneShotAndNeverReplaysMissedEventsOnReconnect() = runBlocking {
        val desk = AlertController(store, null, { null })
        assertTrue(desk.save(rule))
        desk.inspect(feed, market(550000, 0))
        desk.inspect(feed, market(550000, 1, connected = false))
        desk.inspect(feed, market(550500, 2))
        assertTrue(desk.book.value.history.isEmpty())
        desk.inspect(feed, market(550000, 3))
        desk.inspect(feed, market(550100, 4))
        desk.inspect(feed, market(550000, 5))
        desk.inspect(feed, market(551000, 6))
        val restored = AlertController(store, null, { null })
        assertFalse(restored.book.value.rules.single().enabled)
        assertEquals(feed.time + 4, restored.book.value.history.single().time)
        assertEquals("发送中断", restored.book.value.history.single().results[AlertChannel.POPUP])
        assertTrue(restored.toggle(rule.id))
        assertTrue(restored.book.value.rules.single().enabled)
        assertNull(restored.book.value.rules.single().firedAt)
        assertTrue(feed.placed.isEmpty())
    }

    @Test fun editingAndRemovingADrawingDoesNotTriggerSyntheticCrossings() = runBlocking {
        fun line(price: Double) = newDrawing(DrawingTool.HORIZONTAL_LINE, "draw", listOf(DrawingPoint(feed.time, price)))
        var current: Drawing? = line(550100.0)
        val desk = AlertController(store, null, { current })
        desk.save(rule.copy(drawing = DrawingTarget("main", rule.symbol, "draw", DrawingTool.HORIZONTAL_LINE)))
        desk.inspect(feed, market(550000, 0))
        current = line(549000.0)
        desk.inspect(feed, market(550000, 1))
        current = null
        desk.inspect(feed, market(550000, 2))
        assertEquals("绘图不存在或不可用", desk.status.value[rule.id])
        assertTrue(desk.book.value.history.isEmpty())
        current = line(550025.0)
        desk.inspect(feed, market(550000, 3))
        desk.inspect(feed, market(550050, 4))
        assertEquals(feed.time + 4, desk.book.value.history.single().time)
    }

    @Test fun chartAndAlertSubscriptionsAreIndependentAndExpire() = runBlocking {
        withTimeout(6000) {
            val desk = AlertController(store, null, { null })
            desk.chartQuotes(feed, setOf("OTHRZ6"))
            desk.save(rule)
            val running = launch { desk.run(BrokerRegistry(listOf(feed)), player) }
            try {
                desk.status.first { it[rule.id] == "监控中" }
                assertEquals(setOf("OTHRZ6", rule.symbol), feed.quoteWatches.last())
                desk.clearChartQuotes(feed)
                while (feed.quoteWatches.last() != setOf(rule.symbol)) delay(5)
                feed.market.value = market(550125, 1)
                desk.popup.first { it != null }
                while (feed.quoteWatches.last().isNotEmpty()) delay(5)
                assertTrue(feed.placed.isEmpty())
            } finally { running.cancelAndJoin() }
        }
    }

    @Test fun secondRuleOnSameSubscriptionCatchesItsFirstCrossing() = runBlocking {
        withTimeout(6000) {
            val desk = AlertController(store, null, { null })
            desk.save(rule.copy(price = 560000))
            val running = launch { desk.run(BrokerRegistry(listOf(feed)), player) }
            try {
                desk.status.first { it[rule.id] == "监控中" }
                assertTrue(desk.save(rule.copy(id = "second")))
                feed.market.value = market(550125, 1)
                desk.popup.first { it != null }
                assertEquals("second", desk.book.value.history.single().ruleId)
                assertTrue(desk.book.value.rules.single { it.id == rule.id }.enabled)
            } finally { running.cancelAndJoin() }
        }
    }

    @Test fun aFailedChannelDoesNotPreventOtherDeliveriesOrLeakSecrets() = runBlocking {
        withTimeout(6000) {
            val requests = mutableListOf<String>()
            val platform = AlertPlatform(vault, { _, _, _ -> null }, false) { _, _ -> true }
            val desk = AlertController(store, platform, { null }, post = AlertPost { url, _, _, _ ->
                requests += url
                if ("hook" in url) error("Request failed: $url")
                true
            })
            assertTrue(desk.setDestinations(AlertDestinations(ntfy = "https://push.example.org/personal",
                webhook = "https://hook.example.org/private-key")))
            desk.save(rule.copy(channels = setOf(AlertChannel.SYSTEM, AlertChannel.WEBHOOK, AlertChannel.NTFY, AlertChannel.SOUND)))
            val running = launch { desk.run(BrokerRegistry(listOf(feed)), player) }
            try {
                desk.status.first { it[rule.id] == "监控中" }
                feed.market.value = market(550125, 1)
                val record = desk.book.first { it.history.singleOrNull()?.results?.values?.none { value -> value == "待发送" } == true }
                    .history.single()
                assertEquals("发送失败", record.results[AlertChannel.WEBHOOK])
                assertEquals(3, record.results.values.count { it == "已发送" })
                assertEquals(2, requests.size)
                assertFalse("private-key" in store.read("local-alerts-v1").orEmpty())
                assertTrue(desk.setDestinations(null))
                assertNull(vault.read())
            } finally { running.cancelAndJoin() }
        }
    }

    @Test fun burstBetweenUiRefreshesUsesEventTimesAndDoesNotTurnSnapshotsIntoCrosses() = runBlocking {
        withTimeout(6000) {
            val ticks = QuoteEvents()
            ticks.connected(true)
            val source = object : BrokerPlugin by feed { override val quoteEvents = ticks.events }
            val desk = AlertController(store, null, { null })
            desk.save(rule.copy(source = AlertPrice.LAST))
            val running = launch { desk.run(BrokerRegistry(listOf(source)), player) }
            try {
                desk.status.first { it[rule.id] == "等待行情" }
                fun tick(offset: Int, price: Long, seed: Boolean = false) {
                    ticks.publish(rule.symbol, Quote(550000, 550025, feed.time, price), feed.time + offset,
                        trade = true, book = false, snapshot = seed)
                }
                tick(1, 550000)
                tick(2, 550200, true)
                tick(3, 550000)
                ticks.connected(false)
                ticks.connected(true)
                tick(4, 550200)
                tick(5, 550000)
                tick(6, 550200)
                tick(7, 550000)
                desk.popup.first { it != null }
                assertEquals(feed.time + 6, desk.book.value.history.single().time)
                assertTrue(feed.placed.isEmpty())
            } finally { running.cancelAndJoin() }
        }
    }

    @Test fun neverOverwritesDamagedRuleStorage() = runBlocking {
        store.write("local-alerts-v1", "{broken")
        val desk = AlertController(store, null, { null })
        assertNotNull(desk.storageError.value)
        assertFalse(desk.save(rule))
        assertEquals("{broken", store.read("local-alerts-v1"))
    }
}
