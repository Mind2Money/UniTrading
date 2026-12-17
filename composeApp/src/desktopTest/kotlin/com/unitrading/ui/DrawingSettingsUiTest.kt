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
        drawings.update(newDrawing(tool, id, listOf(DrawingPoint(START, 15_000.0), DrawingPoint(START + 60_000L, 15_500.0))))
        drawings.openSettings(id)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.1f), LocalLanguage provides language) {
                TradingTheme { DrawingSettingsDialog(drawings, testInstrument, "Asia/Shanghai") }
            }
        }
    }

    @Test fun positionEditorFitsItsContentsAt110PercentAndKeepsEditsAcrossTabs() =
        runDesktopComposeUiTest(width = 980, height = 960) {
            show(DrawingTool.LONG_POSITION)
            fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(bounds("drawing-settings").height < 620f)
            val account = bounds("settings-param-accountSize")
            val risk = bounds("settings-param-riskPercent")
            assertTrue(account.right < risk.left)
            assertEquals(account.top, risk.top)
            onNodeWithTag("settings-param-accountSize").performTextReplacement("12000")
            onNodeWithTag("settings-param-riskPercent").performTextReplacement("2")
            onNodeWithTag("settings-width-3").performClick()
            onNodeWithTag("settings-dash-DOTTED").performClick()
            onNodeWithTag("settings-color").performClick()
            onNodeWithTag("settings-color-swatch-805AD5").performScrollTo().performClick()
            onNodeWithTag("settings-color-close").performScrollTo().performClick()
            onNodeWithTag("drawing-settings-tab-2").performClick()
            onNodeWithTag("settings-visible-MINUTES").performClick()
            onNodeWithTag("drawing-settings-save").performClick()
            waitForIdle()
            val saved = drawings.drawings.single()
            assertEquals(12000.0, saved.param("accountSize"))
            assertEquals(2.0, saved.param("riskPercent"))
            assertEquals("#805AD5", saved.style.color)
            assertEquals(3f, saved.style.width)
            assertEquals(DrawingDash.DOTTED, saved.style.dash)
            assertEquals(setOf(IntervalBucket.MINUTES), saved.hiddenIntervals)
        }

    @Test fun everyDrawingToolExposesItsSettingsAndCanDismissWithoutChanges() =
        runDesktopComposeUiTest(width = 840, height = 710) {
            val id = drawings.drawings.single().id
            setContent { TradingTheme { DrawingSettingsDialog(drawings, testInstrument, "Asia/Shanghai") } }
            for (tool in DrawingTool.entries) {
                val points = List(tool.anchors.coerceAtLeast(2)) { i -> DrawingPoint(START + 60_000L * i, 15_000.0 + i) }
                val original = newDrawing(tool, id, points)
                runOnIdle {
                    drawings.update(original)
                    drawings.openSettings(id)
                }
                onNodeWithTag("settings-color").assertIsDisplayed()
                onNodeWithTag("settings-width-1").assertIsDisplayed()
                onNodeWithTag("settings-dash-SOLID").assertIsDisplayed()
                onNodeWithTag("drawing-settings-save").assertIsDisplayed()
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
        onNodeWithTag("settings-point-price-1").performScrollTo().performTextReplacement("bad")
        onNodeWithTag("drawing-settings-save").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("settings-point-price-1").performTextReplacement("200")
        onNodeWithTag("settings-make-default").assertIsDisplayed()
        onNodeWithTag("drawing-settings-save").assertIsDisplayed().assertIsEnabled()
        onNodeWithTag("drawing-settings-cancel").performClick()
        waitForIdle()
        assertEquals(original, drawings.drawings.single())
    }
}
