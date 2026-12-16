package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.ui.OfflineOrderBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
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

    @Test fun oldGapRulesAndTemplatesArePreservedWithoutBreakingTheRestOfTheBook() = runBlocking {
        val key = "local-alerts-v1"
        val desk = desk()
        assertTrue(desk.save(rule.copy(signal = ma)))
        assertTrue(desk.saveTemplate(rule.copy(signal = ma)))
        val raw = Json.parseToJsonElement(checkNotNull(store.read(key))).jsonObject
        val original = raw.getValue("rules").jsonArray.single().jsonObject
        val template = raw.getValue("templates").jsonArray.single()
        fun retired(mode: String): JsonObject {
            val signal = original.getValue("signal").jsonObject
            return JsonObject(original + mapOf("id" to JsonPrimitive(mode),
                "signal" to JsonObject(signal + ("mode" to JsonPrimitive(mode)))))
        }
        val old = listOf(retired("GAP_ENTER"), retired("GAP_FILL"))
        val oldTemplate = buildJsonObject { put("id", "legacy"); put("rule", old.last()) }
        store.write(key, JsonObject(raw + mapOf("rules" to JsonArray(old + original),
            "templates" to JsonArray(listOf(template, oldTemplate)))).toString())
        val restored = desk()
        assertNull(restored.storageError.value)
        assertEquals(rule.id, restored.book.value.rules.single().id)
        assertEquals(1, restored.book.value.templates.size)
        assertTrue(restored.pause(rule.id))
        val again = desk().book.value
        assertEquals(old, again.archivedRules)
        assertEquals(oldTemplate, again.archivedTemplates.single())
        assertTrue(again.history.isEmpty())
    }

    @Test fun oldGroupsAndTemplatesAreArchivedWithoutActivatingTheirFirstCondition() = runBlocking {
        val key = "local-alerts-v1"
        val original = desk()
        assertTrue(original.save(rule))
        assertTrue(original.saveTemplate(rule))
        original.tick(0, 549900)
        original.tick(1, 550200)
        val data = Json.parseToJsonElement(checkNotNull(store.read(key))).jsonObject
        val simple = data.getValue("rules").jsonArray.single().jsonObject
        val extra = JsonArray(listOf(buildJsonObject { put("price", 560000L) }))
        val group = JsonObject(simple + mapOf("id" to JsonPrimitive("old"), "additional" to extra))
        val oldTemplate = buildJsonObject { put("id", "template"); put("rule", group) }
        val template = data.getValue("templates").jsonArray.single()
        val legacy = JsonObject(data + mapOf(
            "rules" to JsonArray(listOf(group, JsonObject(simple + ("additional" to JsonArray(emptyList()))))),
            "templates" to JsonArray(listOf(oldTemplate, template))))
        store.write(key, legacy.toString())
        val restored = desk()
        assertNull(restored.storageError.value)
        assertEquals(rule.id, restored.book.value.rules.single().id)
        assertEquals(rule.symbol, restored.book.value.templates.single().rule.symbol)
        assertEquals(1, restored.book.value.history.size)
        restored.tick(2, 549900)
        restored.tick(3, 550200)
        val saved = desk().book.value
        assertEquals(listOf(rule.id, rule.id), saved.history.map { it.ruleId })
        assertEquals(group, saved.archivedRules.single())
        assertEquals(oldTemplate, saved.archivedTemplates.single())
        assertEquals(1, saved.templates.size)
        assertEquals(1, saved.rules.size)
    }

    @Test fun sameBarPolicyAndReconnectNeverBackfill() = runBlocking {
        val desk = desk()
        desk.save(rule.copy(frequency = AlertFrequency.BAR))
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

    @Test fun independentIntervalsAreReleasedOnlyWhenTheirOwnAlertIsPaused() = runBlocking {
        withTimeout(6000) {
            val desk = desk()
            val other = base.other.symbol to Timeframe.M1
            val player = object : TradeSoundPlayer { override suspend fun play(resourcePath: String) {} }
            base.market.value = market(549900, 1)
            desk.chartSeries(feed, listOf(other), emptySet(), base.other.executionSymbol)
            desk.save(rule)
            val frames = listOf(Timeframe.M1, Timeframe.M5, Timeframe.M15)
            frames.forEach { frame ->
                desk.save(rule.copy(id = frame.label, frame = frame, signal = ma))
            }
            val task = launch { desk.run(BrokerRegistry(listOf(feed)), player) }
            try {
                desk.status.first { status -> status[rule.id] == "监控中" && frames.all { status[it.label] == "监控中" } }
                desk.clearChartSeries(feed)
                while (base.watched.last().size != 3) delay(5)
                assertEquals(setOf(Timeframe.M1, Timeframe.M5, Timeframe.M15), base.watched.last().map { it.second }.toSet())
                base.market.value = market(550200, 2)
                desk.popup.first { it != null }
                desk.pause(rule.id)
                desk.pause(Timeframe.M5.label)
                while (base.watched.last().size != 2) delay(5)
                assertEquals(setOf(Timeframe.M1, Timeframe.M15), base.watched.last().map { it.second }.toSet())
                desk.pause(Timeframe.M1.label)
                desk.pause(Timeframe.M15.label)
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
    @Test fun customPineCatalogUsesChartInputsAndIgnoresCommentsAndTooltipExamples() = runBlocking {
        val source = """
            //@version=6
            indicator("Levels")
            tf = input.string("5", "Source")
            value = request.security(syminfo.tickerid, tf, close)
            alertcondition(close > value, message="Crossed", title="Upper")
            if close < value
                alert("Below", alert.freq_once_per_bar)
        """.trimIndent()
        val key = com.unitrading.chart.pine.compilePine(source).inputs.first().key
        val config = IndicatorConfig("active", IndicatorKind.PINE, pineSource = source, pineInputs = mapOf(key to "15"))
        val library = listOf(SavedPineIndicator("dup", "Levels", source),
            SavedPineIndicator("only", "Saved", source.replace("Levels", "Saved")))
        val options = pineAlertChoices(listOf(config), library)
        assertEquals(listOf("Levels", "Saved"), options.map { it.title })
        assertTrue(options.first().dynamic)
        assertEquals(listOf("Upper" to "Crossed"), options.first().conditions)
        assertEquals(config, options.first().firstSignal().config)
        assertFalse(hasDynamicAlerts("""// alert("test")
            input.bool(true, "Any alert() function call")"""))
        assertFalse(supportsAlertScript("""request.security("OTHER", "5", close)"""))
        assertFalse(supportsAlertScript("""import user/library/1"""))
    }

    @Test fun oncePerBarSkipsBaselineAndSurvivesASecondaryFeedWarmup() = runBlocking {
        val desk = desk()
        val baseRule = dynamic("freq_once_per_bar")
        val signal = checkNotNull(baseRule.signal)
        val src = checkNotNull(signal.config.pineSource).replace("plot(close)",
            """[previous, highNow] = request.security(syminfo.tickerid, "5", [close[1], high], lookahead=barmerge.lookahead_on)
plot(previous)""")
        val config = signal.config.copy(pineSource = src)
        val monitored = baseRule.copy(signal = signal.copy(config = config))
        assertTrue(desk.save(monitored))
        var ready = false
        val plugin = object : BrokerPlugin by feed {
            override fun history(symbol: String, timeframe: Timeframe) =
                if (timeframe == Timeframe.M5 && !ready) emptyList() else feed.history(symbol, timeframe)
        }
        suspend fun step(offset: Long, value: Long) = desk.inspect(plugin, market(value, offset))
        step(1, 550100)
        assertEquals("等待指标数据", desk.status.value[rule.id])
        ready = true
        step(2, 550125)
        step(3, 550150)
        assertTrue(desk.book.value.history.isEmpty())
        step(60001, 550175)
        step(60002, 550200)
        assertEquals(1, desk.book.value.history.size)
        assertEquals("监控中", desk.status.value[rule.id])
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

    @Test fun templatesRoundAtTheNewTickWithoutIntermediateTruncation() {
        val preset = AlertPreset("test", rule.copy(price = 550125, condition = AlertCondition.ENTER, upper = 550175))
        val other = spec.copy(priceDecimals = 1, tickSize = 5)
        val next = preset.apply("test", other)
        assertEquals(55015L, next.price)
        assertEquals(55020L, next.upper)
        assertEquals(5501250L, preset.apply("test", spec.copy(priceDecimals = 3, tickSize = 125)).price)
        assertFailsWith<IllegalArgumentException> {
            AlertPreset("huge", rule.copy(price = Long.MAX_VALUE)).apply("test", other.copy(priceDecimals = 8))
        }
    }

    @Test fun diagnosticsAndTemplateAreIndependentOfTheOriginal() = runBlocking {
        val desk = desk()
        val source = rule.copy(frame = Timeframe.M5)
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
        assertEquals(source.frame, next.frame)
        assertEquals(source.condition, next.condition)
        assertTrue(restored.deleteTemplate(template.id))
        assertTrue(restored.book.value.templates.isEmpty())
        assertEquals(1, restored.book.value.rules.size)
    }
}
