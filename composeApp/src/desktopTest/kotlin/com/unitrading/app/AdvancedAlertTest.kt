package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.ui.OfflineOrderBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

class AdvancedAlertTest {
    private val base = OfflineOrderBroker()
    private val spec = base.spec
    private val start = base.time.floorDiv(900000L) * 900000L
    private val store = MemorySnapshotStore()
    private var now = start
    private val reads = mutableMapOf<Timeframe, Int>()
    private val feed = object : BrokerPlugin by base {
        override fun history(symbol: String, timeframe: Timeframe): List<Candle> {
            reads[timeframe] = (reads[timeframe] ?: 0) + 1
            return (1..65).map { i ->
                val price = if (timeframe == Timeframe.M5 && i == 65) 550200L else 550000L
                Candle(start - (66 - i) * timeframe.millis, price, price, price, price, 100)
            }
        }
    }
    private fun desk() = AlertController(store, null, { null }, { now })
    private val rule = AlertRule("phase4", base.descriptor.id, spec.symbol, 2, 25, Timeframe.M1, "Test",
        AlertCondition.UP, 550100L, channels = setOf(AlertChannel.POPUP), frequency = AlertFrequency.EVERY)
    private val ma = IndicatorSignal(IndicatorConfig("study", IndicatorKind.MA, mapOf("period" to 2.0)))
    private fun market(price: Long, offset: Long) = MarketSnapshot(mapOf(spec.symbol to Quote(price, price + 25, start + offset)))
    private suspend fun AlertController.tick(offset: Long, price: Long, sequence: Long? = null) {
        val snapshot = market(price, offset)
        inspect(feed, snapshot, sequence?.let { QuoteEvent(it, spec.symbol, snapshot.quotes[spec.symbol], start + offset,
            trade = false, book = true, snapshot = false) })
    }

    @Test fun distinctSameMillisecondCrossingsSurviveDuplicatesAndReordering() = runBlocking {
        val desk = desk()
        assertTrue(desk.save(rule))
        desk.tick(1, 550000, 1)
        desk.tick(1, 550125, 2)
        desk.tick(1, 550125, 2)
        desk.tick(1, 549900, 3)
        desk.tick(1, 550125, 2)
        desk.tick(1, 550125, 4)
        desk.tick(0, 549900, 5)
        desk.tick(1, 550125, 6)
        assertEquals(2, desk.book.value.history.size)
        assertEquals(4L, desk.health.value.getValue(rule.id).ignored)
        assertEquals(3L, desk.book.value.rules.single().firedOrdinal)
    }

    @Test fun commonIndicatorsReuseWorkEvenWithDifferentIdsAndThresholds() = runBlocking {
        val desk = desk()
        for (i in 0..4) desk.save(rule.copy(id = "study-$i", signal = ma.copy(config = ma.config.copy(id = "id$i"))))
        desk.tick(1, 549900)
        desk.tick(2, 550200)
        assertEquals(5, desk.book.value.history.size)
        assertEquals(1, desk.lastComputations)
        assertEquals(4, desk.lastReused)
        assertEquals(2, reads[Timeframe.M1])
    }

    @Test fun slowerMovingAverageOnlyChangesAfterItsObservedClose() = runBlocking {
        val desk = desk()
        val slow = AlertClause(Timeframe.M5, AlertCondition.ABOVE, 0, signal = ma)
        assertTrue(desk.save(rule.copy(additional = listOf(slow))))
        desk.tick(1, 549900)
        desk.tick(2, 550150)
        desk.tick(3, 549900)
        desk.tick(4, 550150)
        // The forming 5m bar is currently below its average. Its previous close is still above.
        assertEquals(2, desk.book.value.history.size)
        desk.tick(59999, 549900)
        for (i in 1..4) desk.tick(i * 60000L, 549900)
        desk.tick(300000, 550200)
        assertEquals(2, desk.book.value.history.size)
        assertEquals(listOf(true, false), desk.health.value.getValue(rule.id).conditions)
        assertEquals(setOf(Timeframe.M1, Timeframe.M5), reads.keys)
    }

    @Test fun andLevelsFireOnTransitionAndOrCoalescesSimultaneousEvents() = runBlocking {
        val desk = desk()
        val second = AlertClause(Timeframe.M1, AlertCondition.ABOVE, 550200)
        desk.save(rule.copy(condition = AlertCondition.ABOVE, additional = listOf(second)))
        desk.save(rule.copy(id = "any", logic = AlertLogic.ANY,
            additional = listOf(second.copy(condition = AlertCondition.UP))))
        listOf(549900L, 550250, 550275, 550300, 549950, 550325).forEachIndexed { i, price -> desk.tick(i.toLong(), price) }
        assertEquals(2, desk.book.value.history.count { it.ruleId == "any" })
        assertEquals(2, desk.book.value.history.count { it.ruleId == rule.id })
        assertTrue(desk.book.value.history.any { " AND " in it.message })
        assertTrue(desk.book.value.history.any { " OR " in it.message })
        assertEquals(AlertLogic.ANY, desk().book.value.rules.first().logic)
    }

    @Test fun sameBarPolicyAndReconnectNeverBackfill() = runBlocking {
        val desk = desk()
        val extra = AlertClause(Timeframe.M5, AlertCondition.ABOVE, 549900)
        desk.save(rule.copy(additional = listOf(extra), frequency = AlertFrequency.BAR))
        desk.tick(1, 549900)
        desk.tick(2, 550200)
        desk.tick(3, 549900)
        desk.tick(4, 550200)
        val restored = desk()
        restored.tick(5, 549900)
        restored.tick(6, 550200)
        restored.inspect(feed, market(549900, 7).copy(connected = false))
        restored.tick(60002, 550200)
        restored.tick(60003, 550250)
        assertEquals(1, restored.book.value.history.size)
        restored.tick(60004, 549900)
        restored.tick(60005, 550200)
        assertEquals(2, restored.book.value.history.size)
    }

    @Test fun combinedSubscriptionLivesUntilLastRuleIsPaused() = runBlocking {
        withTimeout(6000) {
            val desk = desk()
            val other = base.other.symbol to Timeframe.M1
            val player = object : TradeSoundPlayer { override suspend fun play(resourcePath: String) {} }
            base.market.value = market(549900, 1)
            desk.chartSeries(feed, listOf(other), emptySet(), base.other.executionSymbol)
            desk.save(rule.copy(additional = listOf(AlertClause(Timeframe.M5, AlertCondition.ABOVE, 549900),
                AlertClause(Timeframe.M15, AlertCondition.ABOVE, 549900))))
            val task = launch { desk.run(BrokerRegistry(listOf(feed)), player) }
            try {
                desk.status.first { it[rule.id] == "监控中" }
                desk.clearChartSeries(feed)
                while (base.watched.last().size != 3) delay(5)
                assertEquals(setOf(Timeframe.M1, Timeframe.M5, Timeframe.M15), base.watched.last().map { it.second }.toSet())
                base.market.value = market(550200, 2)
                desk.popup.first { it != null }
                desk.pause(rule.id)
                while (base.watched.last().isNotEmpty()) delay(5)
                assertTrue(base.placed.isEmpty())
            } finally { task.cancelAndJoin() }
        }
    }

    private fun dynamic(freq: String, code: String = "close > 5500"): AlertRule {
        val source = """
            //@version=6
            indicator("Price", overlay=true)
            plot(close)
            if $code
                alert("Price " + str.tostring(close), alert.$freq)
        """.trimIndent()
        return rule.copy(signal = IndicatorSignal(IndicatorConfig("live", IndicatorKind.PINE, pineSource = source),
            pineIndex = -1), condition = AlertCondition.ABOVE)
    }
    @Test fun dynamicPineAllUsesLiveValuesWithoutHistoricalOrSyntheticCloseCalls() = runBlocking {
        val desk = desk()
        assertTrue(desk.save(dynamic("freq_all")))
        desk.tick(1, 550200)
        assertTrue(desk.book.value.history.isEmpty())
        desk.tick(2, 550300)
        desk.tick(2, 550300)
        desk.tick(3, 550400)
        desk.tick(60001, 549900)
        assertEquals(listOf("Price 5504", "Price 5503"), desk.book.value.history.map { it.message })
        assertTrue(base.placed.isEmpty())
    }
    @Test fun dynamicPineOnceAndCloseRespectScriptFrequency() = runBlocking {
        val desk = desk()
        desk.save(dynamic("freq_once_per_bar"))
        desk.save(dynamic("freq_once_per_bar_close", "barstate.isconfirmed and close > 5500").copy(id = "close"))
        desk.tick(1, 549900)
        desk.tick(2, 550300)
        desk.tick(3, 550400)
        assertEquals(listOf("Price 5503"), desk.book.value.history.map { it.message })
        desk.tick(60001, 550500)
        assertEquals(3, desk.book.value.history.size)
        assertEquals("Price 5504", desk.book.value.history.single { it.ruleId == "close" }.message)
        val restored = desk()
        restored.tick(60002, 549900)
        restored.tick(60003, 550600)
        assertEquals(3, restored.book.value.history.size)
        assertFalse(hasDynamicAlerts("// alert(\"skip\")\nplot(close)"))
    }
    @Test fun interruptedStreamAndRestartDoNotInferCrossings() = runBlocking {
        val desk = desk()
        desk.save(rule)
        desk.tick(1, 549900, 1)
        desk.tick(1, 550150, 2)
        val next = desk()
        next.tick(1, 549900, 1)
        next.tick(1, 550150, 2)
        next.tick(1, 549900, 3)
        next.tick(1, 550150, 4)
        assertEquals(1, next.book.value.history.size)
        next.tick(2, 549900, 5)
        now += 123000
        next.tick(3, 550150, 6)
        assertEquals(1, next.book.value.history.size)
        next.tick(4, 549900, 7)
        next.tick(5, 550150, 8)
        assertEquals(2, next.book.value.history.size)
    }

    @Test fun crossingCanWaitForConfirmationOnlyInItsOwnBar() = runBlocking {
        val desk = desk()
        val confirmation = AlertClause(Timeframe.M1, AlertCondition.ABOVE, 550200)
        desk.save(rule.copy(additional = listOf(confirmation)))
        desk.tick(1, 549900)
        desk.tick(2, 550125)
        desk.tick(3, 550225)
        desk.tick(4, 550125)
        desk.tick(5, 550225)
        assertEquals(1, desk.book.value.history.size)
        desk.tick(6, 549900)
        desk.tick(7, 550125)
        desk.tick(60000, 550225)
        assertEquals(1, desk.book.value.history.size)
    }

    @Test fun orDetectsEachNewLevelEvenWhileAnotherRemainsTrue() = runBlocking {
        val desk = desk()
        val second = AlertClause(Timeframe.M1, AlertCondition.ABOVE, 550200)
        desk.save(rule.copy(condition = AlertCondition.ABOVE, logic = AlertLogic.ANY, additional = listOf(second)))
        desk.tick(1, 549900)
        desk.tick(2, 550125)
        desk.tick(3, 550225)
        desk.tick(4, 550250)
        assertEquals(2, desk.book.value.history.size)
    }

    @Test fun aCombinedGapEntryRemainsConsumedAcrossRestart() = runBlocking {
        val desk = desk()
        val gap = AlertClause(Timeframe.M5, AlertCondition.ENTER, 0, signal = ma.copy(mode = SignalMode.GAP_ENTER))
        assertTrue(desk.save(rule.copy(frame = Timeframe.M5, price = 560000, logic = AlertLogic.ANY, additional = listOf(gap))))
        desk.tick(1, 550300)
        desk.tick(2, 550150)
        assertEquals(1, desk.book.value.history.size)
        val next = desk()
        next.tick(3, 550300)
        next.tick(4, 550150)
        assertEquals(1, next.book.value.history.size)
    }

    @Test fun templatesRoundAtTheNewTickWithoutIntermediateTruncation() {
        val preset = AlertPreset("test", rule.copy(price = 550125, additional = listOf(
            AlertClause(Timeframe.M15, AlertCondition.ENTER, 550050, 550175))))
        val other = spec.copy(priceDecimals = 1, tickSize = 5)
        val next = preset.apply("test", other)
        assertEquals(55015L, next.price)
        assertEquals(55005L, next.additional.single().price)
        assertEquals(55020L, next.additional.single().upper)
        assertEquals(5501250L, preset.apply("test", spec.copy(priceDecimals = 3, tickSize = 125)).price)
        assertFailsWith<IllegalArgumentException> {
            AlertPreset("huge", rule.copy(price = Long.MAX_VALUE)).apply("test", other.copy(priceDecimals = 8))
        }
    }

    @Test fun diagnosticsAndTemplateAreIndependentOfTheOriginal() = runBlocking {
        val desk = desk()
        val source = rule.copy(additional = listOf(AlertClause(Timeframe.M5, AlertCondition.ABOVE, 549900)))
        desk.save(source)
        desk.tick(0, 549900)
        desk.tick(1, 550200)
        val health = desk.health.value.getValue(source.id)
        assertEquals(start + 1, health.quoteTime)
        assertEquals(now, health.calculated)
        assertEquals("行情静默", health.state("监控中", now + 120_000))
        assertTrue(desk.saveTemplate(desk.book.value.rules.single()))
        val restored = desk()
        val template = restored.book.value.templates.single()
        assertFalse(template.rule.enabled)
        val next = template.apply("alternate", base.other)
        assertNotEquals(source.id, next.id)
        assertEquals("alternate", next.feed)
        assertEquals(base.other.symbol, next.symbol)
        assertNull(next.firedAt)
        assertEquals(source.additional, next.additional)
        assertTrue(restored.deleteTemplate(template.id))
        assertTrue(restored.book.value.templates.isEmpty())
        assertEquals(1, restored.book.value.rules.size)
    }
}
