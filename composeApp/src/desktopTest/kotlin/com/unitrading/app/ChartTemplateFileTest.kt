package com.unitrading.app

import com.unitrading.broker.Timeframe
import com.unitrading.chart.*
import com.unitrading.chart.pine.pineCompileCache
import com.unitrading.ui.colorHex
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

class ChartTemplateFileTest {
    private fun transfer(runtime: TradingRuntime, setPeriod: (Timeframe, Int?) -> Unit = { _, _ -> }) =
        ChartTransfer(runtime, "main", Timeframe.M1, false, { true }, setPeriod)

    @Test fun transferCarriesChartAndPineButNoAccountOrOtherWorkspaceData() = runBlocking {
        val from = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
        val store = MemorySnapshotStore()
        val to = TradingRuntime(store, includeDemoBrokers = true)
        val source = """//@version=6
indicator("Demo", overlay=true)
n = input.int(5, "Period")
plot(ta.ema(close, n))"""
        val key = pineCompileCache.compile(source).inputs.single().key
        val scripts = listOf(IndicatorConfig("test", IndicatorKind.PINE, pineSource = source, pineInputs = mapOf(key to "12")),
            IndicatorConfig("vol", IndicatorKind.VOLUME, colors = mapOf("up" to "#00CC7740"), volumeOnPrice = true))
        val template = ChartTemplate("我的图表", scripts, PriceAxisSettings(inverted = true))
        assertTrue(from.theme.apply(ThemeSettings(colors = mapOf("UP" to "#123456", "GRID" to "#1010101A"))))
        assertTrue(from.chartPreferences.apply(ChartPreferences(chartStyles = mapOf("main" to ChartStyle.HOLLOW),
            lastSymbols = mapOf("private-account" to "SECRET"), axisColors = AxisColors(label = "#11223380",
                priceLinePattern = IndicatorLinePattern.DASHED, askLinePattern = IndicatorLinePattern.DOTTED))))
        val bytes = transfer(from).export(template)
        assertFalse("SECRET" in bytes.decodeToString())
        val file = ChartTemplateFile.decode(bytes)
        assertEquals(template, file.template)
        var frame: Timeframe? = null
        transfer(to) { value, ticks -> frame = value; assertNull(ticks) }.apply(file)
        assertEquals(Timeframe.M1, frame)
        assertEquals(scripts, IndicatorController(store).settings.value.indicators)
        assertEquals(ChartStyle.HOLLOW, to.chartPreferences.preferences.value.styleForChart("main"))
        assertTrue(to.chartPreferences.priceAxis.value.inverted)
        assertEquals("#11223380", to.chartPreferences.preferences.value.axisColors.label)
        assertEquals(IndicatorLinePattern.DASHED, to.chartPreferences.preferences.value.axisColors.priceLinePattern)
        assertEquals(IndicatorLinePattern.DOTTED, to.chartPreferences.preferences.value.axisColors.askLinePattern)
        assertEquals("#1010101A", ThemeController(store).settings.value.colors["GRID"])
        assertEquals("#123456", ThemeController(store).settings.value.colors["UP"])
    }

    @Test fun applyingAQuoteTemplateToASplitDoesNotModifyTheMainLayout() = runBlocking {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, includeDemoBrokers = true)
        val axis = PriceAxisSettings(bidAskLines = true, inverted = true)
        val source = ChartTemplate("Quotes", emptyList(), axis)
        val file = ChartTemplateFile.decode(transfer(runtime).export(source))
        val transfer = ChartTransfer(runtime, "c1s1", Timeframe.M1, false, { true }, { _, _ -> })
        transfer.apply(file)
        val saved = ChartPreferencesController(store).preferences.value
        assertEquals(axis, saved.axisForLayout("c1s1"))
        assertEquals(PriceAxisSettings(), saved.axisForLayout("c1"))
        assertEquals(PriceAxisSettings(), saved.axisForLayout("main"))
        assertEquals(PriceAxisSettings(), runtime.chartPreferences.priceAxis.value)
        assertFalse(saved.priceAxisConfigured)
    }

    @Test fun rejectsInvalidOrUnsupportedFilesBeforeChangingSettings() = runBlocking {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
        val original = runtime.chartPreferences.preferences.value
        val transfer = transfer(runtime)
        val template = ChartTemplate("Test", emptyList(), PriceAxisSettings())
        val file = ChartTemplateFile.decode(transfer.export(template))
        assertFails { ChartTemplateFile.decode("{}".encodeToByteArray()) }
        assertFails { file.copy(version = 2).encode() }
        assertFails { transfer.apply(file.copy(rangeTicks = 2)) }
        assertFails { transfer.apply(file.copy(style = ChartStyle.LINE, template = template.copy(
            indicators = listOf(IndicatorConfig("bad", IndicatorKind.PINE, pineSource = "!!!"))))) }
        assertEquals(original, runtime.chartPreferences.preferences.value)
    }

    @Test fun onlyReferencedPineLibrariesTravelAndConflictsCannotOverwriteCode() = runBlocking {
        val from = TradingRuntime(MemorySnapshotStore())
        val to = TradingRuntime(MemorySnapshotStore())
        val path = "Test/Levels/1"
        val module = """//@version=6
library("Levels")
export level(float price) => price + 1"""
        val source = """//@version=6
indicator("Demo")
import Test/Levels/1
plot(Levels.level(close))"""
        assertNull(from.indicatorLibrary.installPineLibrary(path, module))
        assertNull(from.indicatorLibrary.installPineLibrary("Test/Levels/2", module.replace("+ 1", "+ 2")))
        val template = ChartTemplate("test", listOf(IndicatorConfig("demo", IndicatorKind.PINE,
            pineSource = source)), PriceAxisSettings())
        val file = ChartTemplateFile.decode(transfer(from).export(template))
        assertEquals(mapOf(path to module), file.libraries)
        transfer(to).apply(file)
        assertEquals(file.libraries, to.indicatorLibrary.settings.value.pineLibraries)
        assertFails { transfer(to).apply(file.copy(libraries = mapOf(path to module.replace("+ 1", "+ 2")))) }
        assertEquals(module, to.indicatorLibrary.settings.value.pineLibraries[path])
    }

    @Test fun legacyRgbAndNewAlphaRoundTrip() {
        for (hex in listOf("#010203", "#11223300", "#99EE8080", "#FFF00001")) {
            assertEquals(hex, colorHex(checkNotNull(parseHexColor(hex))))
        }
        assertEquals(1f, parseHexColor("#112233")!!.alpha)
        assertNull(parseHexColor("#112233AA00"))
    }
}
