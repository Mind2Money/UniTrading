package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.ui.OfflineOrderBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class AlertWindowTest {
    private val feed = OfflineOrderBroker()
    private val store = MemorySnapshotStore()
    private val player = object : TradeSoundPlayer { override suspend fun play(resourcePath: String) {} }
    private val monday = Instant.parse("2026-07-06T13:30:00Z").toEpochMilliseconds()
    private val rule = AlertRule("r", feed.descriptor.id, feed.spec.symbol, 2, 25, Timeframe.M1,
        "Morning", AlertCondition.UP, 550100, frequency = AlertFrequency.EVERY,
        schedule = AlertSchedule(endMinute = 571), channels = setOf(AlertChannel.POPUP))
    private fun market(time: Long, price: Long) = MarketSnapshot(
        mapOf(rule.symbol to Quote(price, price + 25, time)), time, connected = true)

    @Test fun newWindowRejectsCachedTicksAndNeverInheritsAClosedCrossing() = runTest {
        var now = monday - 1
        val desk = AlertController(store, null, { null }, { now }, storageDispatcher = StandardTestDispatcher(testScheduler))
        assertTrue(desk.save(rule))
        assertTrue(desk.saveTemplate(rule))
        val restored = AlertController(store, null, { null })
        assertEquals(rule.schedule, restored.book.value.rules.single().schedule)
        assertEquals(rule.schedule, restored.book.value.templates.single().apply(rule.feed, feed.spec).schedule)
        desk.inspect(feed, market(now, 550000))
        assertEquals(OUTSIDE_SCHEDULE, desk.status.value[rule.id])
        now++
        desk.inspect(feed, market(now - 1, 550000))
        assertNull(desk.health.value[rule.id])
        desk.inspect(feed, market(now, 550125))
        assertTrue(desk.book.value.history.isEmpty())
        desk.inspect(feed, market(++now, 550025))
        desk.inspect(feed, market(++now, 550100))
        assertEquals(now, desk.book.value.history.single().time)
        desk.inspect(feed, market(++now, 550025))
        now = monday + 60_000
        desk.inspect(feed, market(now - 1, 550200))
        assertEquals(OUTSIDE_SCHEDULE, desk.status.value[rule.id])
        assertEquals(1, desk.book.value.history.size)
        assertTrue(desk.moveLevel(rule.id, 550100, 550125))
        assertTrue(desk.book.value.rules.single().enabled)
        assertTrue(feed.placed.isEmpty())
    }

    @Test fun afterSleepEvenAnAdjacentDailyBarStartsWithAFreshBaseline() = runTest {
        var now = monday
        val desk = AlertController(store, null, { null }, { now }, storageDispatcher = StandardTestDispatcher(testScheduler))
        assertTrue(desk.save(rule.copy(frame = Timeframe.D1)))
        desk.inspect(feed, market(now, 550000))
        now += 86_400_000
        desk.inspect(feed, market(now, 550125))
        assertTrue(desk.book.value.history.isEmpty())
        desk.inspect(feed, market(++now, 550000))
        desk.inspect(feed, market(++now, 550150))
        assertEquals(now, desk.book.value.history.single().time)
    }

    @Test fun timerReleasesOnlyScheduledDemandAndSuppressesFalseOutages() = runTest {
        val start = monday - 180_350
        val desk = AlertController(store, null, { null }, { start + currentTime },
            storageDispatcher = StandardTestDispatcher(testScheduler))
        val indicator = rule.copy(id = "indicator", signal = IndicatorSignal(IndicatorConfig("ema", IndicatorKind.EXPMA)))
        assertTrue(desk.save(indicator))
        desk.chartQuotes(feed, setOf(feed.other.symbol))
        feed.market.value = MarketSnapshot(connected = false)
        val job = backgroundScope.launch { desk.run(BrokerRegistry(listOf(feed)), player) }
        try {
            advanceTimeBy(180_350)
            assertEquals(setOf(feed.other.symbol), feed.quoteWatches.last())
            assertTrue(feed.watched.isEmpty())
            assertEquals(OUTSIDE_SCHEDULE, desk.status.value[indicator.id])
            assertNull(desk.monitorNotice.value)
            runCurrent()
            assertEquals(setOf(rule.symbol, feed.other.symbol), feed.quoteWatches.last())
            assertEquals(listOf(rule.symbol to rule.frame), feed.watched.last())
            advanceTimeBy(10_001)
            assertEquals("行情已断开", desk.monitorNotice.value?.changes?.single()?.label)
            desk.monitorNotice.value = null
            advanceTimeBy(50_000)
            assertEquals(setOf(feed.other.symbol), feed.quoteWatches.last())
            assertTrue(feed.watched.last().isEmpty())
            assertEquals(OUTSIDE_SCHEDULE, desk.status.value[indicator.id])
            advanceTimeBy(180_000)
            assertNull(desk.monitorNotice.value)
            assertTrue(desk.book.value.history.isEmpty())
        } finally { job.cancelAndJoin() }
    }

    @Test fun sharedQuoteStreamCannotActivateScheduledRuleEarly() = runTest {
        val desk = AlertController(store, null, { null }, { monday - 1_000 + currentTime },
            storageDispatcher = StandardTestDispatcher(testScheduler))
        desk.save(rule)
        desk.save(rule.copy(id = "unrestricted", schedule = null))
        feed.market.value = market(monday - 1_000, 550000)
        val job = backgroundScope.launch { desk.run(BrokerRegistry(listOf(feed)), player) }
        try {
            runCurrent()
            feed.market.value = market(monday - 900, 550125)
            runCurrent()
            assertEquals("unrestricted", desk.book.value.history.single().ruleId)
            advanceTimeBy(1_001)
            feed.market.value = market(monday + 1, 550125)
            runCurrent()
            assertEquals(1, desk.book.value.history.size)
            feed.market.value = market(monday + 2, 550000)
            runCurrent()
            feed.market.value = market(monday + 3, 550125)
            runCurrent()
            assertEquals(1, desk.book.value.history.count { it.ruleId == rule.id })
        } finally { job.cancelAndJoin() }
    }
}
