package com.unitrading.app

import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.PriceScaleMode
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ChartTemplatesTest {
    @Test fun legacyAxisColorsAcceptIndependentLinePatternsAndRestoreDefaults() = runTest {
        val store = MemorySnapshotStore()
        store.write("chart-v1", """{"axisColors":{"priceLine":"#12345680","askLine":"#223344"},"showHistory":false}""")
        val controller = ChartPreferencesController(store)
        val old = controller.preferences.value.axisColors
        assertEquals("#12345680", old.priceLine)
        assertEquals(IndicatorLinePattern.DOTTED, old.priceLinePattern)
        assertEquals(IndicatorLinePattern.DASHED, old.askLinePattern)
        val updated = old.copy(priceLinePattern = IndicatorLinePattern.SOLID, askLinePattern = IndicatorLinePattern.SOLID)
        assertTrue(controller.setAxisColors(updated))
        val reopened = ChartPreferencesController(store)
        assertEquals(updated, reopened.preferences.value.axisColors)
        assertFalse(reopened.preferences.value.showHistory)
        assertTrue(reopened.setAxisColors(AxisColors()))
        assertEquals(AxisColors(), ChartPreferencesController(store).preferences.value.axisColors)
    }

    @Test fun oldPriceButtonIsIgnoredAndTemplatesCannotReplaceApplicationColors() = runTest {
        val store = MemorySnapshotStore()
        store.write("chart-templates-v1", """[{"name":"old","indicators":[],"axis":{"showPlus":false,"left":true}}]""")
        val axis = ChartTemplateController(store).templates.value.single().axis
        assertTrue(axis.left)
        val colors = AxisColors("#445566", "#777777", "#010203", "#202020", "#808080")
        val preferences = ChartPreferencesController(store)
        assertTrue(preferences.setAxisColors(colors))
        preferences.selectPriceAxis(axis)
        assertTrue(preferences.savePriceAxis())
        assertEquals(colors, ChartPreferencesController(store).preferences.value.axisColors)
        assertFalse("showPlus" in store.read("chart-v1").orEmpty())
    }

    @Test fun pineSourceSurvivesTemplateAndChartStorageWithoutLeakingToAnotherChart() = runTest {
        val store = MemorySnapshotStore()
        val pine = IndicatorConfig("pine", IndicatorKind.PINE, visible = false,
            pineSource = "//@version=6\nindicator(\"自定义指标\", overlay=true)\nplot(close, color=#FF8800)")
        val template = ChartTemplate("Pine layout", listOf(pine), PriceAxisSettings(bidAskLines = true))
        assertTrue(ChartTemplateController(store).save(template))
        val saved = ChartTemplateController(store).templates.value.single()
        assertEquals(template, saved)
        val runtime = TradingRuntime(store)
        assertTrue(runtime.indicatorsForChart("split1").apply(IndicatorSettings(saved.indicators)))
        val reopened = TradingRuntime(store)
        assertEquals(listOf(pine), reopened.indicatorsForChart("split1").settings.value.indicators)
        assertEquals(emptyList(), reopened.indicatorsForChart("split2").settings.value.indicators)
    }

    @Test fun savesReplacesAndRemovesTemplatesWithoutTouchingOtherSettings() = runTest {
        val store = MemorySnapshotStore()
        store.write("chart-v1", """{"showHistory":false}""")
        val templates = ChartTemplateController(store)
        val axis = PriceAxisSettings(mode = PriceScaleMode.PERCENT, inverted = true)
        val indicator = IndicatorConfig("one", IndicatorKind.MA)
        assertTrue(templates.save(ChartTemplate("  日内  ", listOf(indicator), axis)))
        val restored = ChartTemplateController(store)
        assertEquals(listOf(ChartTemplate("日内", listOf(indicator), axis)), restored.templates.value)
        assertFalse(ChartPreferencesController(store).historyVisible.value)
        assertTrue(restored.save(ChartTemplate("日内", emptyList(), PriceAxisSettings())))
        assertEquals(1, restored.templates.value.size)
        assertTrue(restored.templates.value.single().indicators.isEmpty())
        assertFalse(restored.save(ChartTemplate("  ", emptyList(), axis)))
        assertTrue(restored.delete("日内"))
        assertTrue(ChartTemplateController(store).templates.value.isEmpty())
    }
}
