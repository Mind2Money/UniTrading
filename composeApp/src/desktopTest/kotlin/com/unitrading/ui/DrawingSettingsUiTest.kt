package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.UiLanguage
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.ChartOrderActions
import com.unitrading.chart.TradingChart
import com.unitrading.chart.drawing.*
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DrawingSettingsUiTest {
    private val drawings = ChartDrawings(DrawingLibrary(MemorySnapshotStore(), Dispatchers.Unconfined)).apply {
        bind("TEST")
        addHorizontalLine(DrawingPoint(START, 15_000.0))
    }

    private fun ComposeUiTest.show(tool: DrawingTool, language: UiLanguage = UiLanguage.CHINESE) {
        val id = drawings.drawings.single().id
        drawings.update(newDrawing(tool, id, listOf(DrawingPoint(START, 15_000.0), DrawingPoint(START + 60_000L, 15_000.0)) +
            if (tool.isPosition) listOf(DrawingPoint(START, 15_500.0), DrawingPoint(START, 14_500.0)) else emptyList()))
        drawings.openSettings(id)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.1f), LocalLanguage provides language) {
                TradingTheme { DrawingSettingsDialog(drawings, testInstrument) }
            }
        }
    }

    @Test fun positionDialogUsesCurrentTickAfterSwitchingTheSameChartFromIndexToOil() =
        runDesktopComposeUiTest(width = 1000, height = 930) {
            val index = testInstrument.copy(symbol = "MES", priceDecimals = 6, tickSize = 250_000, displayPriceDecimals = 2)
            val oil = index.copy(symbol = "@MCL", tickSize = 10_000, tickValueMicrosPerLot = 1_000_000)
            val spec = mutableStateOf(index)
            val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") },
                { _, _ -> }, false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
            val bars = List(100) { i -> Candle(START + i * 60_000L, 79_500_000, 79_750_000, 79_250_000, 79_500_000) }
            setContent {
                TradingTheme {
                    TradingChart("test", spec.value, null, bars, Timeframe.M1, {}, emptyList(), emptyList(),
                        null, null, null, null, emptyList(), actions, modifier = Modifier.fillMaxSize(),
                        chrome = ChartChrome(drawings = drawings, sharedToolbar = true, desktopAxisStyle = true))
                }
            }
            runOnIdle {
                assertEquals("MES", drawings.symbol)
                spec.value = oil
            }
            runOnIdle {
                assertEquals("@MCL", drawings.symbol)
                val entry = DrawingPoint(START, 79_500_000.0)
                drawings.addHorizontalLine(entry)
                val id = drawings.drawings.single().id
                drawings.update(newDrawing(DrawingTool.LONG_POSITION, id, listOf(entry, entry.copy(timeMs = START + 60_000),
                    entry.copy(price = 80_000_000.0), entry.copy(price = 79_000_000.0))))
                drawings.openSettings(id)
            }
            fun field(name: String) = onNodeWithTag("settings-param-" + name).performScrollTo()
            onNodeWithTag("position-tick-size").assertTextContains("@MCL · 0.01/tick")
            field("entry").performTextReplacement("79.491")
            onNodeWithTag("position-entry-error").assertTextContains("@MCL · 1 tick = 0.01", substring = true)
            onNodeWithTag("drawing-settings-save").assertIsNotEnabled()
            field("entry").performTextReplacement("79.49")
            onNodeWithTag("position-entry-error").assertDoesNotExist()
            field("tp-ticks").performTextReplacement("60")
            field("sl-ticks").performTextReplacement("30")
            field("tp-price").assertTextContains("80.09")
            field("sl-price").assertTextContains("79.19")
            onNodeWithTag("drawing-settings-save").assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(listOf(79_490_000.0, 79_490_000.0, 80_090_000.0, 79_190_000.0),
                drawings.drawings.single().points.map { it.price })
        }

    @Test fun typedCrudeOilLongPricesSaveAndReopen() = crudeOilPosition(true, "79.49")
    @Test fun typedCrudeOilShortPricesSaveAndReopenWithFullWidthDecimal() = crudeOilPosition(false, "79．49")

    private fun crudeOilPosition(long: Boolean, entry: String) = runDesktopComposeUiTest(width = 820, height = 920) {
        // Tradovate keeps six decimals internally, while a chart can also use native cent units.
        val spec = testInstrument.copy(symbol = if (long) "@MCL" else "CLF7", priceDecimals = if (long) 6 else 2,
            tickSize = if (long) 10_000 else 1, displayPriceDecimals = 2, quantityDecimals = 0,
            minLotsHundredths = 100, lotStepHundredths = 100, tickValueMicrosPerLot = if (long) 1_000_000 else 10_000_000)
        val tool = if (long) DrawingTool.LONG_POSITION else DrawingTool.SHORT_POSITION
        val id = drawings.drawings.single().id
        val sign = if (long) 1 else -1
        fun point(cents: Int) = DrawingPoint(START, (cents * spec.tickSize).toDouble())
        drawings.update(newDrawing(tool, id, listOf(point(7900), point(7900).copy(timeMs = START + 60_000),
            point(7900 + sign * 20), point(7900 - sign * 10))))
        drawings.openSettings(id)
        setContent { TradingTheme { DrawingSettingsDialog(drawings, spec) } }
        fun field(name: String) = onNodeWithTag("settings-param-" + name).performScrollTo()
        field("accountSize").performTextReplacement("25000")
        onNodeWithTag("position-risk-unit").performClick()
        onNodeWithTag("position-risk-unit-USD").performClick()
        field("riskPercent").performTextReplacement("500")
        field("entry").performTextClearance()
        field("entry").performTextInput(entry)
        field("tp-ticks").performTextReplacement("60")
        field("sl-ticks").performTextReplacement("30")
        fun assertLevels() {
            field("entry").assertTextContains("79.49")
            field("tp-price").assertTextContains(if (long) "80.09" else "78.89")
            field("sl-price").assertTextContains(if (long) "79.19" else "79.79")
            onNodeWithTag("drawing-settings-save").assertIsEnabled()
        }
        assertLevels()
        onNodeWithTag("drawing-templates").performClick()
        onNodeWithTag("settings-make-default").assertIsEnabled().performClick()
        onNodeWithTag("drawing-settings-save").performClick()
        waitForIdle()
        assertEquals(500.0, drawings.drawings.single().position.riskAmount)
        assertTrue(drawings.hasDefault(tool))
        runOnIdle { drawings.openSettings(id) }
        assertLevels()
        field("tp-ticks").assertTextContains("60")
        field("sl-ticks").assertTextContains("30")
    }

    @Test fun positionEditorFitsItsContentsAt110PercentAndKeepsEditsAcrossTabs() =
        runDesktopComposeUiTest(width = 980, height = 960) {
            show(DrawingTool.LONG_POSITION)
            fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(bounds("drawing-settings").height < 920f)
            val account = bounds("settings-param-accountSize")
            val risk = bounds("settings-param-riskPercent")
            assertTrue(account.top < risk.top)
            assertEquals(account.left, risk.left)
            onNodeWithTag("settings-param-accountSize").performTextReplacement("12000")
            onNodeWithTag("settings-param-riskPercent").performTextReplacement("2")
            onNodeWithTag("settings-param-tp-ticks").performScrollTo().performTextReplacement("10")
            onNodeWithTag("settings-param-tp-price").assertTextContains("152.50")
            onNodeWithTag("drawing-settings-tab-1").performClick()
            onNodeWithTag("settings-width-3").performClick()
            onNodeWithTag("settings-dash-DOTTED").performClick()
            onNodeWithTag("settings-color").performClick()
            onNodeWithTag("settings-color-swatch-805AD5").performScrollTo().performClick()
            onNodeWithTag("settings-color-close").performScrollTo().performClick()
            onNodeWithTag("drawing-settings-tab-2").performClick()
            onNodeWithTag("indicator-visibility-minutes").performClick()
            onNodeWithTag("drawing-settings-save").performClick()
            waitForIdle()
            val saved = drawings.drawings.single()
            assertEquals(12000.0, saved.param("accountSize"))
            assertEquals(2.0, saved.param("riskPercent"))
            assertEquals("#805AD5", saved.style.color)
            assertEquals(3f, saved.style.width)
            assertEquals(DrawingDash.DOTTED, saved.style.dash)
            assertEquals(false, saved.visibleOn(com.unitrading.broker.Timeframe.M1))
            assertEquals(15250.0, saved.points[2].price)
        }

    @Test fun invalidTickEditsCannotBeSavedAsTemplates() =
        runDesktopComposeUiTest(width = 820, height = 960) {
            show(DrawingTool.LONG_POSITION)
            onNodeWithTag("settings-param-sl-price").performScrollTo().performTextReplacement("151.00")
            onNodeWithTag("drawing-settings-tab-1").performClick()
            onNodeWithTag("drawing-settings-save").assertIsNotEnabled()
            onNodeWithTag("drawing-templates").performClick()
            onNodeWithTag("settings-make-default").assertIsNotEnabled()
            onNodeWithTag("template-save-as").assertIsNotEnabled()
        }

    @Test fun invalidTickEditsCannotBeSavedFromAnotherTabAndStatsAreMultiSelect() =
        runDesktopComposeUiTest(width = 820, height = 960) {
            show(DrawingTool.LONG_POSITION)
            onNodeWithTag("settings-param-sl-price").performScrollTo().performTextReplacement("151.00")
            onNodeWithTag("drawing-settings-tab-1").performClick()
            onNodeWithTag("drawing-settings-save").assertIsNotEnabled()
            onNodeWithTag("position-statistics").performScrollTo().performClick()
            onNodeWithTag("position-stat-TP_TICKS").performScrollTo().assertIsOn().performClick()
            onNodeWithTag("position-stat-QUANTITY").performScrollTo().assertIsOff().performClick()
            onNodeWithTag("position-stat-QUANTITY").assertIsOn()
            onNodeWithTag("position-statistics-done").performScrollTo().performClick()
            onNodeWithTag("drawing-settings-tab-0").performClick()
            onNodeWithTag("settings-param-sl-price").performScrollTo().assertTextContains("151.00").performTextReplacement("147.50")
            onNodeWithTag("settings-param-sl-ticks").assertTextContains("10")
            onNodeWithTag("drawing-settings-save").assertIsEnabled().performClick()
            waitForIdle()
            val result = drawings.drawings.single()
            assertTrue(PositionStat.QUANTITY in result.position.statistics)
            assertTrue(PositionStat.TP_TICKS !in result.position.statistics)
            assertEquals(14750.0, result.points[3].price)
        }

    @Test fun everyDrawingToolExposesItsSettingsAndCanDismissWithoutChanges() =
        runDesktopComposeUiTest(width = 840, height = 710) {
            val id = drawings.drawings.single().id
            setContent { TradingTheme { DrawingSettingsDialog(drawings, testInstrument) } }
            for (tool in DrawingTool.entries) {
                val points = List(tool.anchors.coerceAtLeast(2)) { i -> DrawingPoint(START + 60_000L * i, 15_000.0 + i) }
                val original = newDrawing(tool, id, points)
                runOnIdle {
                    drawings.update(original)
                    drawings.openSettings(id)
                }
                onNodeWithText("坐标").assertDoesNotExist()
                if (tool.isPosition) onNodeWithTag("drawing-settings-tab-1").performClick()
                onNodeWithTag("settings-color").assertIsDisplayed()
                onNodeWithTag("settings-width-1").assertIsDisplayed()
                onNodeWithTag("settings-dash-SOLID").assertIsDisplayed()
                onNodeWithTag("drawing-settings-save").assertIsDisplayed()
                onNodeWithText("可见范围").performClick()
                for (unit in listOf("seconds", "minutes", "hours", "days")) {
                    onNodeWithTag("indicator-visibility-" + unit + "-slider").assertExists()
                }
                onNodeWithTag("indicator-visibility-range").assertIsOn()
                onNodeWithTag("drawing-settings-cancel").performClick()
                runOnIdle { assertEquals(original, drawings.drawings.single(), tool.name) }
            }
        }

    @Test fun narrowEnglishToolKeepsActionsVisibleWhileRowsScroll() = runDesktopComposeUiTest(width = 360, height = 560) {
        show(DrawingTool.RECTANGLE, UiLanguage.ENGLISH)
        val original = drawings.drawings.single()
        onNodeWithTag("drawing-settings-tab-1").performClick()
        onNodeWithTag("settings-text").performScrollTo().performTextReplacement("hello")
        onNodeWithTag("settings-font-20").performScrollTo().performClick()
        onNodeWithTag("drawing-settings-tab-2").performClick()
        onNodeWithText("day").assertExists()
        onNodeWithText("Sun").assertDoesNotExist()
        onNodeWithTag("indicator-visibility-minutes-from").performScrollTo().performTextReplacement("0")
        onNodeWithTag("drawing-settings-save").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("indicator-visibility-minutes-from").performTextReplacement("200")
        onNodeWithTag("drawing-templates").assertIsDisplayed()
        onNodeWithTag("drawing-settings-save").assertIsDisplayed().assertIsEnabled()
        onNodeWithTag("drawing-settings-cancel").performClick()
        waitForIdle()
        assertEquals(original, drawings.drawings.single())
    }
}
