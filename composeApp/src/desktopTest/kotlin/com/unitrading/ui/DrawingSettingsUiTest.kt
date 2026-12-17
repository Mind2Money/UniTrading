package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.UiLanguage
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

    @Test fun invalidTickEditsCannotBeSavedFromAnotherTabAndStatsAreMultiSelect() =
        runDesktopComposeUiTest(width = 820, height = 960) {
            show(DrawingTool.LONG_POSITION)
            onNodeWithTag("settings-param-sl-price").performScrollTo().performTextReplacement("151.00")
            onNodeWithTag("drawing-settings-tab-1").performClick()
            onNodeWithTag("drawing-settings-save").assertIsNotEnabled()
            onNodeWithTag("settings-make-default").assertIsNotEnabled()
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
        onNodeWithTag("settings-make-default").assertIsDisplayed()
        onNodeWithTag("drawing-settings-save").assertIsDisplayed().assertIsEnabled()
        onNodeWithTag("drawing-settings-cancel").performClick()
        waitForIdle()
        assertEquals(original, drawings.drawings.single())
    }
}
