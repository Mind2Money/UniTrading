package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.ui.OfflineOrderBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

class IndicatorAlertTest {
    private val broker = OfflineOrderBroker()
    private val spec = broker.spec
    private val store = MemorySnapshotStore()
    private val start = broker.time.floorDiv(60_000L) * 60_000L
    private fun bar(offset: Int, close: Long = 550000, volume: Long = 100) =
        Candle(start + offset * 60_000L, close, close, close, close, volume)
    private val prefix = (-80..-1).map { bar(it) }
    private var candles = prefix
    private val feed = object : BrokerPlugin by broker {
        override fun history(symbol: String, timeframe: Timeframe) = candles
    }
    private val player = object : TradeSoundPlayer { override suspend fun play(resourcePath: String) {} }
    private val ma = IndicatorSignal(IndicatorConfig("frozen", IndicatorKind.MA, mapOf("period" to 3.0)))
    private val rule = AlertRule("study", feed.descriptor.id, spec.symbol, 2, 25, Timeframe.M1, "MA",
        AlertCondition.UP, 550000, channels = setOf(AlertChannel.POPUP), frequency = AlertFrequency.BAR, signal = ma)
    private fun market(price: Long, time: Long, connected: Boolean = true) = MarketSnapshot(
        mapOf(spec.symbol to Quote(price, price + 25, time, price)), connected = connected)
    private fun controller() = AlertController(store, null, { null })
    private fun pine(expression: String) = IndicatorSignal(IndicatorConfig("pine", IndicatorKind.PINE,
        pineSource = "//@version=6\nindicator(\"Price\")\nalertcondition($expression, title=\"Level\", message=\"Value {{close}}\")"),
        pineTitle = "Level")

    @Test fun independentIntervalSurvivesChangingSymbolClosingChartAndStoppingOneRule() = runBlocking {
        withTimeout(8000) {
            val desk = controller()
            val target = spec.symbol to Timeframe.M1
            val other = broker.other.symbol to Timeframe.M5
            broker.market.value = market(549900, start + 1)
            desk.chartSeries(feed, listOf(target), emptySet(), spec.executionSymbol)
            desk.chartQuotes(feed, setOf(spec.symbol))
            assertTrue(desk.save(rule))
            assertTrue(desk.save(rule.copy(id = "second")))
            val task = launch { desk.run(BrokerRegistry(listOf(feed)), player) }
            try {
                desk.status.first { it.values.count { label -> label == "监控中" } == 2 }
                assertEquals(listOf(target), broker.watched.last())
                desk.chartSeries(feed, listOf(other), setOf(other), broker.other.executionSymbol)
                desk.chartQuotes(feed, setOf(broker.other.symbol))
                while (broker.watched.last() != listOf(other, target)) delay(5)
                desk.clearChartSeries(feed)
                desk.clearChartQuotes(feed)
                desk.pause("second")
                while (broker.watched.last() != listOf(target) || broker.quoteWatches.last() != setOf(spec.symbol)) delay(5)
                broker.market.value = market(550100, start + 2)
                desk.popup.first { it != null }
                val hit = desk.book.value.history.single()
                assertEquals(rule.id, hit.ruleId)
                assertEquals(spec.symbol, hit.symbol)
                assertEquals(550100L, hit.price)
                assertEquals(spec.executionSymbol, hit.contract)
                desk.delete(rule.id)
                while (broker.watched.last().isNotEmpty() || broker.quoteWatches.last().isNotEmpty()) delay(5)
                assertTrue(broker.placed.isEmpty())
            } finally { task.cancelAndJoin() }
        }
    }

    @Test fun ticksAndBackfillsDeduplicateAcrossReconnectAndRestart() = runBlocking {
        val desk = controller()
        assertTrue(desk.save(rule))
        desk.inspect(feed, market(549900, start + 1))
        candles = (-80..-1).map { bar(it, 540000) }
        desk.inspect(feed, market(549900, start + 1).copy(revision = 2))
        desk.inspect(feed, market(549900, start + 2))
        assertTrue(desk.book.value.history.isEmpty())
        desk.inspect(feed, market(550100, start + 3))
        desk.inspect(feed, market(550100, start + 3))
        desk.inspect(feed, market(549800, start + 2))
        desk.inspect(feed, market(549800, start + 4))
        desk.inspect(feed, market(550200, start + 5))
        assertEquals(start + 3, desk.book.value.history.single().time)
        candles = prefix
        val restored = controller()
        assertEquals(ma, restored.book.value.rules.single().signal)
        restored.inspect(feed, market(549900, start + 6))
        restored.inspect(feed, market(550100, start + 7))
        restored.inspect(feed, market(549900, start + 8))
        restored.inspect(feed, market(549900, start + 9, false))
        restored.inspect(feed, market(550100, start + 60_001))
        assertEquals(1, restored.book.value.history.size)
        restored.inspect(feed, market(549900, start + 60_002))
        restored.inspect(feed, market(550100, start + 60_003))
        assertEquals(2, restored.book.value.history.size)
    }

    @Test fun sameSymbolHeikinAlertsKeepTheRawTriggerPrice() = runBlocking {
        val desk = controller()
        val signal = pine("""request.security(ticker.heikinashi(syminfo.tickerid), "", close) > 5500""")
        assertTrue(supportsAlertScript(signal.config.pineSource!!))
        assertFalse(supportsAlertScript("""request.security(ticker.heikinashi("OTHER"), "5", close)"""))
        assertTrue(desk.save(rule.copy(signal = signal, condition = AlertCondition.ABOVE, frequency = AlertFrequency.EVERY)))
        desk.inspect(feed, market(549900, start + 1))
        desk.inspect(feed, market(550300, start + 2))
        assertEquals(550300L, desk.book.value.history.single().price)
    }

    @Test fun alertMonitorRunsPineInAlertMode() = runBlocking {
        val desk = controller()
        val signal = pine("runtime.calculation.mode == runtime.calculation.mode.alert and close > 5500")
        assertTrue(desk.save(rule.copy(signal = signal, condition = AlertCondition.ABOVE, frequency = AlertFrequency.EVERY)))
        desk.inspect(feed, market(549900, start + 1))
        desk.inspect(feed, market(550100, start + 2))
        assertEquals(start + 2, desk.book.value.history.single().time)
    }

    @Test fun pineUsesNamedConditionAndOnlyFreshRisingEdges() = runBlocking {
        val desk = controller()
        val script = pine("close > 5500")
        assertTrue(desk.save(rule.copy(signal = script, condition = AlertCondition.ABOVE, frequency = AlertFrequency.EVERY)))
        val restored = controller()
        assertEquals(script, restored.book.value.rules.single().signal)
        listOf(550100L, 550200, 549900, 550025, 550075, 550075, 549900, 550025).forEachIndexed { i, price ->
            restored.inspect(feed, market(price, start + i))
        }
        assertEquals(listOf(start + 7, start + 3), restored.book.value.history.map { it.time })
        assertFalse(supportsAlertScript("plot(request.security(s, '5', close))"))
    }

    @Test fun confirmedPineSeesOnlyLastObservedBarAndSkipsGaps() = runBlocking {
        val desk = controller()
        val script = pine("barstate.isconfirmed and close > 5500")
        desk.save(rule.copy(signal = script, condition = AlertCondition.ABOVE, frequency = AlertFrequency.CLOSE))
        desk.inspect(feed, market(549900, start + 1))
        desk.inspect(feed, market(550100, start + 55_000))
        assertTrue(desk.book.value.history.isEmpty())
        desk.inspect(feed, market(549900, start + 60_000))
        desk.inspect(feed, market(550100, start + 60_001))
        desk.inspect(feed, market(549900, start + 300_000))
        assertEquals(start + 55_000, desk.book.value.history.single().time)
        assertEquals(550100L, desk.book.value.history.single().price)
    }

    @Test fun snapshotsCannotBecomeDelayedCloseNotifications() = runBlocking {
        val desk = controller()
        desk.save(rule.copy(condition = AlertCondition.ABOVE, frequency = AlertFrequency.CLOSE))
        desk.save(rule.copy(id = "price", signal = null, condition = AlertCondition.ABOVE, frequency = AlertFrequency.CLOSE))
        val seed = market(550200, start + 1)
        desk.inspect(feed, seed, QuoteEvent(1, rule.symbol, seed.quotes[rule.symbol], start + 1, true, false, true))
        desk.inspect(feed, market(549900, start + 60_001))
        assertTrue(desk.book.value.history.isEmpty())
        desk.inspect(feed, market(550200, start + 60_002))
        desk.inspect(feed, market(549900, start + 120_001))
        assertEquals(setOf("price", rule.id), desk.book.value.history.map { it.ruleId }.toSet())
        assertTrue(desk.book.value.history.all { it.time == start + 60_002 })
    }

    @Test fun missingAndPartialHistoryWarmUpWithoutFiring() = runBlocking {
        val desk = controller()
        desk.save(rule)
        candles = emptyList()
        desk.inspect(feed, market(549900, start + 1))
        assertEquals("等待指标数据", desk.status.value[rule.id])
        candles = listOf(bar(-1))
        desk.inspect(feed, market(549900, start + 2))
        candles = prefix
        desk.inspect(feed, market(550100, start + 3))
        assertTrue(desk.book.value.history.isEmpty())
        assertEquals("监控中", desk.status.value[rule.id])
        desk.inspect(feed, market(549900, start + 4))
        desk.inspect(feed, market(550100, start + 5))
        assertEquals(start + 5, desk.book.value.history.single().time)
    }

    @Test fun volumeComparesWithCompletedBarsAndIgnoresRepeatedTrueValues() = runBlocking {
        val desk = controller()
        val signal = IndicatorSignal(IndicatorConfig("vol", IndicatorKind.VOLUME))
        desk.save(rule.copy(signal = signal, condition = AlertCondition.ABOVE, frequency = AlertFrequency.EVERY))
        listOf(70L, 149, 151, 152, 180).forEachIndexed { i, volume ->
            candles = prefix + bar(0, volume = volume)
            desk.inspect(feed, market(550025, start + i))
        }
        assertEquals(start + 2, desk.book.value.history.single().time)
    }

    @Test fun dualAveragesBollingerAndMacdUseTheSameOutputsAsTheChart() {
        val signals = listOf(
            ma, ma.copy(mode = SignalMode.PAIR),
            IndicatorSignal(IndicatorConfig("ema", IndicatorKind.EXPMA), mode = SignalMode.PAIR),
            IndicatorSignal(IndicatorConfig("boll", IndicatorKind.BOLL), line = 0),
            IndicatorSignal(IndicatorConfig("macd", IndicatorKind.MACD)),
            IndicatorSignal(IndicatorConfig("zero", IndicatorKind.MACD), mode = SignalMode.LEVEL, line = 2),
            IndicatorSignal(IndicatorConfig("rsi", IndicatorKind.RSI), level = 70.0),
        )
        for (signal in signals) {
            val test = rule.copy(signal = signal)
            assertNull(test.validation(), signal.description)
            val monitor = IndicatorMonitor()
            assertNull(monitor.observe(test, spec, prefix, start + 1, 549900))
            val hit = assertNotNull(monitor.observe(test, spec, prefix, start + 2, 550100), signal.description)
            val computed = computeIndicator(signal.config, prefix + bar(0, 550100))[signal.line].values.last()
            assertEquals(computed, if (signal.mode == SignalMode.PRICE) hit.bounds.low else hit.value, 0.0001)
        }
    }

    @Test fun pineRequestsStaySubscribedWithoutAChartAndReleaseOnPause() = runBlocking {
        withTimeout(12_000) {
            val desk = controller()
            val src = """
                //@version=6
                indicator("MTF", overlay=true)
                tf = input.string("5", "Source")
                [lastTime, lastClose] = request.security(syminfo.tickerid, tf, [time[1], close[1]], lookahead=barmerge.lookahead_on)
                if close > lastClose
                    alert("Above " + str.tostring(lastClose), alert.freq_once_per_bar)
            """.trimIndent()
            val config = IndicatorConfig("mtf", IndicatorKind.PINE, pineSource = src)
            val study = IndicatorSignal(config, pineIndex = -1)
            val target = spec.symbol to Timeframe.M1
            val requested = spec.symbol to Timeframe.M5
            val five = Timeframe.M5.millis
            val plugin = object : BrokerPlugin by broker {
                override fun history(symbol: String, timeframe: Timeframe) = if (timeframe == Timeframe.M1) prefix
                    else (-20..0).map { Candle((start / five + it) * five, 550000, 550000, 550000, 550000) }
            }
            broker.market.value = market(549900, start + 1)
            desk.chartSeries(plugin, listOf(target, requested), emptySet(), spec.executionSymbol)
            assertTrue(desk.save(rule.copy(signal = study, condition = AlertCondition.ABOVE, frequency = AlertFrequency.EVERY)))
            val task = launch { desk.run(BrokerRegistry(listOf(plugin)), player) }
            try {
                desk.status.first { it[rule.id] == "监控中" }
                desk.clearChartSeries(plugin)
                broker.market.value = market(550125, start + 2)
                desk.popup.first { it != null }
                assertEquals(setOf(target, requested), broker.watched.last().toSet())
                assertEquals("Above 5500", desk.book.value.history.single().message)
                desk.pause(rule.id)
                while (broker.watched.last().isNotEmpty()) delay(5)
                assertTrue(broker.placed.isEmpty())
            } finally { task.cancelAndJoin() }
        }
    }

    @Test fun movesRespectTickAndZoneAndCannotRevivePausedRules() = runBlocking {
        val desk = controller()
        desk.save(rule.copy(signal = null, condition = AlertCondition.ENTER, upper = 550500))
        assertFalse(desk.moveLevel(rule.id, 550000, 550001))
        assertFalse(desk.moveLevel(rule.id, 550000, 550500))
        assertTrue(desk.moveLevel(rule.id, 550000, 550025))
        assertFalse(desk.moveLevel(rule.id, 550000, 550075))
        assertTrue(desk.moveLevel(rule.id, 550500, 550450))
        desk.pause(rule.id)
        assertFalse(desk.moveLevel(rule.id, 550025, 550050))
        assertFalse(desk.book.value.rules.single().enabled)
    }

}
