package com.unitrading.app

import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.DEFAULT_INDICATOR_GUIDE_COLOR
import com.unitrading.chart.IndicatorLineStyle
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.PINE_CALCULATED_BARS_INPUT
import com.unitrading.chart.pine.MAX_PINE_INPUTS
import com.unitrading.chart.pine.PINE_STRICT_REQUESTS_INPUT
import com.unitrading.chart.pine.preparePineV5Import
import com.unitrading.chart.pine.compilePine
import com.unitrading.chart.validPineInputs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.test.*

class IndicatorSettingsTest {
    // The public JSON shape used before Pine input settings were added.
    @Serializable
    private data class LegacyIndicator(
        val id: String,
        val kind: IndicatorKind,
        val params: Map<String, Double> = emptyMap(),
        val colors: Map<String, String> = emptyMap(),
        val visible: Boolean = true,
        val referenceLevels: List<Double>? = null,
        val referenceColors: Map<String, String> = emptyMap(),
        val lineStyles: Map<String, IndicatorLineStyle> = emptyMap(),
        val pineSource: String? = null,
    )

    @Serializable
    private data class LegacyIndicators(val indicators: List<LegacyIndicator>)

    @Test fun pineInputsPersistWithoutBreakingTheOlderIndicatorFormat() = runTest {
        val source = "//@version=6\nindicator(\"Test\")\nint n = input.int(3, \"Period\")\nplot(close)\n"
        val inputs = mapOf("3:n" to "8")
        val config = IndicatorConfig("pine", IndicatorKind.PINE, pineSource = source, pineInputs = inputs)
        val store = MemorySnapshotStore()
        assertTrue(IndicatorController(store).apply(IndicatorSettings(listOf(config))))
        val persisted = store.read("indicators-v1")!!
        val legacy = Json.decodeFromString<LegacyIndicators>(persisted).indicators.single()
        assertTrue(legacy.pineSource!!.startsWith(source))
        assertTrue(legacy.pineSource.endsWith("7d")) // Last UTF-8 byte of the encoded JSON object.
        assertFalse(persisted.contains("\"pineInputs\""))
        assertEquals(config, IndicatorController(store).settings.value.indicators.single())
        assertEquals(config, Json.decodeFromString<IndicatorSettings>(persisted).indicators.single())

        val untouched = config.copy(pineInputs = emptyMap())
        assertEquals(source, Json.decodeFromString<LegacyIndicators>(Json.encodeToString(IndicatorSettings(listOf(untouched))))
            .indicators.single().pineSource)
    }

    @Test fun oldVersionCanBeReopenedForEditingButFailsRestoreValidation() = runTest {
        val source = "//@version=5\nindicator(\"Test\")\nplot(close)"
        val oldJson = Json.encodeToString(LegacyIndicators(listOf(LegacyIndicator("pine", IndicatorKind.PINE, pineSource = source))))
        val store = MemorySnapshotStore().apply { write("indicators-v1", oldJson) }
        val chart = IndicatorController(store)
        chart.restorePine()
        assertTrue(chart.error.value.orEmpty().contains("仅支持 Pine v6"))
        assertEquals(source, chart.settings.value.indicators.single().pineSource)
        assertEquals(oldJson, store.read("indicators-v1"))
        assertTrue(chart.update { listOf(it.single().copy(pineSource = source.replace("version=5", "version=6"))) })
        assertNull(chart.error.value)
    }

    @Test fun largePineInputSetsAndCalculationBarsSurviveStorage() = runTest {
        val source = buildString {
            appendLine("//@version=6")
            appendLine("indicator(\"Many inputs\")")
            repeat(66) { index -> appendLine("n$index = input.int(2)") }
            appendLine("plot(n65)")
        }
        val inputs = compilePine(source).inputs.associate { it.key to "3" } + (PINE_CALCULATED_BARS_INPUT to "10000")
        val store = MemorySnapshotStore()
        val config = IndicatorConfig("pine", IndicatorKind.PINE, pineSource = source, pineInputs = inputs)
        assertTrue(IndicatorController(store).apply(IndicatorSettings(listOf(config))))
        assertEquals(inputs, IndicatorController(store).settings.value.indicators.single().pineInputs)
    }

    @Test fun strictRequestSettingSurvivesSaveAndDoesNotUseAScriptInputSlot() = runTest {
        val overrides = mapOf(PINE_STRICT_REQUESTS_INPUT to "true", PINE_CALCULATED_BARS_INPUT to "1200")
        val max = (1..MAX_PINE_INPUTS).associate { "$it:n" to "1" } + overrides
        assertTrue(validPineInputs(max))
        assertFalse(validPineInputs(max + ("900:m" to "2")))
        assertFalse(validPineInputs(overrides + (PINE_STRICT_REQUESTS_INPUT to "sometimes")))
        val migrated = preparePineV5Import("""
            //@version=5
            indicator("dynamic", dynamic_requests=true)
            plot(request.security("", "5", close))
        """.trimIndent())
        val config = IndicatorConfig("pine", IndicatorKind.PINE, pineSource = migrated.source, pineInputs = overrides)
        val store = MemorySnapshotStore()
        assertTrue(IndicatorController(store).apply(IndicatorSettings(listOf(config))))
        val reopened = IndicatorController(store)
        reopened.restorePine()
        assertNull(reopened.error.value)
        assertEquals(config, reopened.settings.value.indicators.single())
        assertEquals(5, compilePine(reopened.settings.value.indicators.single().pineSource!!).program.version)
    }

    @Test fun invalidPineSettingsCommentIsNotRemovedAndStorageLimitIsEnforced() {
        val malformed = "//@version=5\nindicator(\"Test\")\n// unitrading:pinesettings:v1:not-hex"
        val oldJson = Json.encodeToString(LegacyIndicators(listOf(LegacyIndicator("p", IndicatorKind.PINE, pineSource = malformed))))
        assertEquals(malformed, Json.decodeFromString<IndicatorSettings>(oldJson).indicators.single().pineSource)
        val source = "x".repeat(MAX_PINE_SOURCE_LENGTH - 1)
        assertFailsWith<IllegalArgumentException> {
            IndicatorConfig("p", IndicatorKind.PINE, pineSource = source, pineInputs = mapOf("1:x" to "2")).validate()
        }
    }
    @Test fun eachChartRemovesAndRestoresItsOwnIndicatorsAndDrawings() = runTest {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store)
        val first = runtime.indicatorsForChart("split1")
        val second = runtime.indicatorsForChart("split2")
        val ema = IndicatorSettings(listOf(IndicatorConfig("ema", IndicatorKind.EXPMA)))
        val rsi = IndicatorSettings(listOf(IndicatorConfig("rsi", IndicatorKind.RSI)))
        assertTrue(first.apply(ema))
        assertTrue(second.apply(rsi))
        assertTrue(first.apply(IndicatorSettings()))
        assertEquals(rsi, second.settings.value)
        assertTrue(first.undo())
        assertEquals(ema, first.settings.value)
        assertEquals(ema, TradingRuntime(store).indicatorsForChart("split1").settings.value)

        val firstDrawing = runtime.drawingsForChart("split1").apply { bind("TESTZ6") }
        val secondDrawing = runtime.drawingsForChart("split2").apply { bind("TESTZ6") }
        firstDrawing.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(1_000L, 100.0))
        secondDrawing.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(1_000L, 200.0))
        firstDrawing.removeAllDrawings()
        assertEquals(0, firstDrawing.drawingCount())
        assertEquals(1, secondDrawing.drawingCount())
        firstDrawing.undo()
        assertEquals(1, firstDrawing.drawingCount())
        assertEquals(1, secondDrawing.drawingCount())
    }
    @Test fun lineStylesPersistPerSeriesAndOldSettingsKeepDefaults() = runTest {
        val old = Json.decodeFromString<IndicatorSettings>("""{"indicators":[{"id":"b","kind":"BOLL"}]}""")
        assertEquals(IndicatorLineStyle(), old.indicators.single().lineStyle("上轨"))
        val styles = mapOf("上轨" to IndicatorLineStyle(3f, IndicatorLinePattern.DASHED), "下轨" to IndicatorLineStyle(2f, IndicatorLinePattern.DOTTED))
        val store = MemorySnapshotStore()
        assertTrue(IndicatorController(store).apply(IndicatorSettings(listOf(old.indicators.single().copy(lineStyles = styles)))))
        val restored = IndicatorController(store).settings.value.indicators.single()
        assertEquals(styles, restored.lineStyles)
        assertEquals(IndicatorLineStyle(), restored.lineStyle("中轨"))
        assertFailsWith<IllegalArgumentException> { restored.copy(lineStyles = mapOf("上轨" to IndicatorLineStyle(0f))).validate() }
        assertFailsWith<IllegalArgumentException> { restored.copy(lineStyles = mapOf("错误" to IndicatorLineStyle())).validate() }
        assertFailsWith<IllegalArgumentException> { IndicatorConfig("v", IndicatorKind.VOLUME, lineStyles = mapOf("成交量" to IndicatorLineStyle())).validate() }
    }
    private val custom = IndicatorSettings(listOf(
        IndicatorConfig("1", IndicatorKind.EXPMA, mapOf("period" to 30.0), mapOf("EXPMA" to "#FF0000")),
        IndicatorConfig("2", IndicatorKind.BOLL, mapOf("period" to 20.0, "width" to 2.5)),
        IndicatorConfig("3", IndicatorKind.RSI, visible = false, referenceLevels = listOf(25.5, 50.0, 75.25),
            referenceColors = mapOf("25.5" to "#123456", "75.25" to "#ABCDEF")),
        IndicatorConfig("4", IndicatorKind.RSI, referenceLevels = emptyList()),
        IndicatorConfig("5", IndicatorKind.RSI, referenceColors = mapOf("30" to "#FEDCBA")),
    ))

    @Test fun savedIndicatorsSurviveRuntimeRestartIndependentlyOfTheme() = runTest {
        val store = MemorySnapshotStore()
        val first = TradingRuntime(store)
        assertEquals(IndicatorSettings(), first.indicators.settings.value)
        assertTrue(first.indicators.apply(custom))
        val reopened = TradingRuntime(store)
        assertEquals(custom, reopened.indicators.settings.value)
        val rsi = reopened.indicators.settings.value.indicators[2]
        assertEquals("#123456", rsi.guideColor(25.5))
        assertEquals(DEFAULT_INDICATOR_GUIDE_COLOR, rsi.guideColor(50.0))
        assertEquals("#ABCDEF", rsi.guideColor(75.25))
        assertEquals(ThemeSettings().withIndependentCandleParts(), reopened.theme.settings.value)
        assertNull(store.read("atlas-demo"))
        assertEquals(custom, Json.decodeFromString<IndicatorSettings>(store.read("indicators-v1")!!))
    }

    @Test fun oldSettingsKeepDefaultGuidesAndEmptyLevelsStayDisabledAfterRestart() = runTest {
        val original = """{"indicators":[{"id":"rsi","kind":"RSI"},{"id":"kdj","kind":"KDJ"}]}"""
        val store = MemorySnapshotStore().apply { write("indicators-v1", original) }
        val controller = IndicatorController(store)
        assertNull(controller.error.value)
        assertEquals(listOf(30.0, 70.0), controller.settings.value.indicators[0].guides)
        assertEquals(emptyMap(), controller.settings.value.indicators[0].referenceColors)
        assertEquals(DEFAULT_INDICATOR_GUIDE_COLOR, controller.settings.value.indicators[0].guideColor(30.0))
        assertEquals(listOf(20.0, 80.0), controller.settings.value.indicators[1].guides)
        assertEquals(original, store.read("indicators-v1"))
        val edited = controller.settings.value.indicators.map { if (it.kind == IndicatorKind.RSI) it.copy(referenceLevels = emptyList()) else it }
        assertTrue(controller.apply(IndicatorSettings(edited)))
        val reopened = IndicatorController(store)
        assertEquals(emptyList(), reopened.settings.value.indicators[0].guides)
        assertEquals(listOf(20.0, 80.0), reopened.settings.value.indicators[1].guides)
    }

    @Test fun legacyCustomLevelsWithoutColorsStillLoad() {
        val original = """{"indicators":[{"id":"rsi","kind":"RSI","referenceLevels":[25.5,75.25]}]}"""
        val store = MemorySnapshotStore().apply { write("indicators-v1", original) }
        val controller = IndicatorController(store)
        assertNull(controller.error.value)
        val rsi = controller.settings.value.indicators.single()
        assertEquals(listOf(25.5, 75.25), rsi.guides)
        assertTrue(rsi.guides.all { rsi.guideColor(it) == DEFAULT_INDICATOR_GUIDE_COLOR })
        assertEquals(original, store.read("indicators-v1"))
    }

    @Test fun invalidSavedGuideColorsFallBackWithoutOverwritingStorage() {
        for (config in listOf(
            IndicatorConfig("rsi", IndicatorKind.RSI, referenceColors = mapOf("30" to "red")),
            IndicatorConfig("rsi", IndicatorKind.RSI, referenceColors = mapOf("50" to "#123456")),
            IndicatorConfig("rsi", IndicatorKind.RSI, referenceLevels = emptyList(), referenceColors = mapOf("30" to "#123456")),
            IndicatorConfig("kdj", IndicatorKind.KDJ, referenceColors = mapOf("20" to "#123456")),
        )) {
            val original = Json.encodeToString(IndicatorSettings(listOf(config)))
            val store = MemorySnapshotStore().apply { write("indicators-v1", original) }
            val controller = IndicatorController(store)
            assertEquals(IndicatorSettings(), controller.settings.value)
            assertNotNull(controller.error.value)
            assertEquals(original, store.read("indicators-v1"))
        }
    }

    @Test fun invalidStacksAndDiskFailureKeepTheSavedStack() = runTest {
        val store = object : SnapshotStore {
            override fun read(key: String): String? = null
            override fun write(key: String, value: String) { error("disk full") }
        }
        val controller = IndicatorController(store)
        assertFailsWith<IllegalArgumentException> { controller.apply(IndicatorSettings(listOf(IndicatorConfig("1", IndicatorKind.MA), IndicatorConfig("1", IndicatorKind.RSI)))) }
        assertFailsWith<IllegalArgumentException> {
            controller.apply(IndicatorSettings(List(26) { IndicatorConfig("$it", IndicatorKind.MA) }))
        }
        assertFailsWith<IllegalArgumentException> { controller.apply(IndicatorSettings(listOf(IndicatorConfig("1", IndicatorKind.MA, mapOf("period" to 0.0))))) }
        assertFalse(controller.apply(custom))
        assertEquals(IndicatorSettings(), controller.settings.value)
        assertNotNull(controller.error.value)
    }

    @Test fun twentyFiveIndicatorsPersistAndAnAdditionalIndicatorIsRejected() = runTest {
        val store = MemorySnapshotStore()
        val controller = IndicatorController(store)
        val indicators = List(25) { index ->
            IndicatorConfig("$index", if (index == 0) IndicatorKind.MA else IndicatorKind.PINE)
        }
        assertTrue(controller.update { indicators })
        assertFalse(controller.update { it + IndicatorConfig("extra", IndicatorKind.PINE) })
        assertTrue(controller.error.value.orEmpty().contains("25"))
        assertEquals(indicators, controller.settings.value.indicators)
        assertEquals(indicators, IndicatorController(store).settings.value.indicators)
    }

    @Test fun corruptOrUnknownSavedIndicatorsFallBackToAnEmptyStack() {
        for (saved in listOf("broken", """{"indicators":[{"id":"1","kind":"UNKNOWN_INDICATOR"}]}""", """{"indicators":[{"id":"1","kind":"RSI","params":{"period":0.0}}]}""")) {
            val store = MemorySnapshotStore().apply { write("indicators-v1", saved) }
            val controller = IndicatorController(store)
            assertEquals(IndicatorSettings(), controller.settings.value, saved)
            assertNotNull(controller.error.value, saved)
            assertEquals(saved, store.read("indicators-v1"), "fallback must not overwrite the stored value")
        }
    }
}
