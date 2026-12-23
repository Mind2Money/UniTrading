package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.unitrading.app.InterfaceGuide
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.chart.drawing.ChartCursor
import com.unitrading.chart.drawing.DrawingTool
import com.unitrading.chart.drawing.formatRatio
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

/** The left toolbar arms tools; drawings are placed, selected, edited and removed on the real chart. */
class DrawingToolbarUiTest {
    @get:Rule val compose = createComposeRule()
    private val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
    private val drawings get() = runtime.drawings

    private fun show() {
        // The first-run guide otherwise covers the toolbar in this small test window.
        runBlocking { runtime.tradingPreferences.finishGuide(InterfaceGuide.WORKSPACE) }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { Box(Modifier.fillMaxSize()) { TradingScreen(runtime) } } }
        compose.waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun clickChart(fx: Float, fy: Float) {
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * fx, size.height * fy)); press(); release() }
        compose.waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun hoverChart(fx: Float, fy: Float) {
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * fx, size.height * fy)); moveBy(Offset(1f, 0f)) }
        compose.waitForIdle()
    }

    @Test fun drawsATrendLineFromTheToolbarAndRemovesIt() {
        show()
        compose.onNodeWithTag("drawing-group-TREND").performClick()
        compose.waitForIdle()
        assertEquals(DrawingTool.TREND_LINE, drawings.tool)
        clickChart(.3f, .6f)
        hoverChart(.5f, .4f)
        clickChart(.6f, .3f)
        assertEquals(1, drawings.drawings.size)
        assertNull(drawings.tool)
        compose.onNodeWithTag("drawing-bar").assertExists("the quick bar opens on the new drawing")
        compose.onNodeWithTag("drawing-bar-remove").performClick()
        compose.waitForIdle()
        assertTrue(drawings.drawings.isEmpty())
        compose.onNodeWithTag("drawing-bar").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun shiftTogglesTheLinePreviewWithoutAnotherMouseMove() {
        show()
        compose.onNodeWithTag("drawing-group-TREND").performClick()
        clickChart(.25f, .6f)
        hoverChart(.65f, .5f)
        val chart = compose.onNodeWithTag("trading-chart")
        val free = compose.runOnIdle { drawings.draft!!.points }
        assertNotEquals(free.first().price, free.last().price)
        chart.performKeyInput { keyDown(Key.ShiftLeft) }
        compose.runOnIdle { assertEquals(free.first().price, drawings.draft!!.points.last().price) }
        chart.performKeyInput { keyUp(Key.ShiftLeft) }
        compose.runOnIdle { assertEquals(free, drawings.draft!!.points) }
        chart.performKeyInput { keyDown(Key.ShiftRight) }
        clickChart(.6f, .48f)
        chart.performKeyInput { keyUp(Key.ShiftRight) }
        compose.runOnIdle { assertEquals(free.first().price, drawings.drawings.single().points.last().price) }
    }

    @Test fun flyoutChoosesFibonacciAndDeleteKeyRemovesIt() {
        show()
        compose.onNodeWithTag("drawing-group-FIB-menu").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawing-tool-FIB_RETRACEMENT").performClick()
        compose.waitForIdle()
        assertEquals(DrawingTool.FIB_RETRACEMENT, drawings.tool)
        clickChart(.3f, .7f)
        clickChart(.6f, .25f)
        assertEquals(DrawingTool.FIB_RETRACEMENT, drawings.drawings.single().tool)
        compose.onNodeWithTag("trading-chart").requestFocus()
        compose.onNodeWithTag("trading-chart").performKeyInput { pressKey(Key.Delete) }
        compose.waitForIdle()
        assertTrue(drawings.drawings.isEmpty())
    }

    @Test fun visibilityEditorReplacesCoordinatesAndKeepsAnchors() {
        show()
        compose.onNodeWithTag("drawing-group-TREND").performClick()
        compose.waitForIdle()
        clickChart(.3f, .6f)
        clickChart(.6f, .3f)
        val original = drawings.drawings.single().points.first().timeMs
        compose.onNodeWithTag("drawing-bar-settings").performClick()
        compose.onNodeWithTag("drawing-settings-tab-2").performClick()
        compose.onNodeWithTag("settings-point-time-0").assertDoesNotExist()
        compose.onNodeWithTag("indicator-visibility-minutes-through").performTextReplacement("15")
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        assertEquals(original, drawings.drawings.single().points.first().timeMs)
        assertEquals(15, drawings.drawings.single().visibility.range(com.unitrading.chart.IndicatorInterval.MINUTES).through)
    }

    @Test fun settingsDialogEditsStyleAndCancelRestores() {
        show()
        compose.onNodeWithTag("drawing-group-TREND").performClick()
        compose.waitForIdle()
        clickChart(.3f, .6f)
        clickChart(.6f, .3f)
        val original = drawings.drawings.single()
        compose.onNodeWithTag("drawing-bar-settings").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("settings-width-4").performClick()
        compose.waitForIdle()
        assertEquals(4f, drawings.drawings.single().style.width, "preview applies at once")
        compose.onNodeWithTag("drawing-settings-cancel").performClick()
        compose.waitForIdle()
        assertEquals(original, drawings.drawings.single())
        compose.onNodeWithTag("drawing-bar-settings").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("settings-width-1").performClick()
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        assertEquals(1f, drawings.drawings.single().style.width)
    }

    /** A reported bug: a Fibonacci set up in its settings could not be kept for the next one. */
    @Test fun theSettingsDialogSavesEverySettingAsTheToolsDefault() {
        show()
        fun drawFib(top: Float) {
            compose.onNodeWithTag("drawing-group-FIB-menu").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("drawing-tool-FIB_RETRACEMENT").performClick()
            compose.waitForIdle()
            clickChart(.3f, .7f)
            clickChart(.6f, top)
        }
        drawFib(.25f)
        val factory = drawings.drawings.single().levels
        compose.onNodeWithTag("drawing-bar-settings").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawing-templates").assertIsDisplayed()
        compose.onNodeWithTag("settings-levels-value-1").performTextReplacement("0.3")
        compose.onNodeWithTag("settings-levels-visible-2").performClick()
        compose.onNodeWithTag("drawing-templates").performClick()
        compose.onNodeWithTag("settings-make-default").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("settings-default-status").assertTextContains("已设为默认", substring = true)
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        val saved = drawings.drawings.single().levels
        assertEquals(.3, saved[1].value)
        assertFalse(saved[2].visible)

        drawFib(.35f)
        assertEquals(saved, drawings.drawings.last().levels, "the next Fibonacci starts with the saved levels")
        compose.onNodeWithTag("drawing-bar-settings").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawing-templates").performClick()
        compose.onNodeWithTag("settings-reset-default").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("settings-levels-value-1").assertTextContains(formatRatio(factory[1].value).replace('−', '-'))
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        assertEquals(factory, drawings.drawings.last().levels)
        drawFib(.45f)
        assertEquals(factory, drawings.drawings.last().levels, "back to the built-in levels")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun textToolEditsOnTheChartWithoutADialog() {
        show()
        compose.onNodeWithTag("drawing-group-ANNOTATION").performClick()
        compose.waitForIdle()
        assertEquals(DrawingTool.TEXT, drawings.tool)
        clickChart(.5f, .5f)
        val field = compose.onNodeWithTag("drawing-text")
        field.assertIsFocused()
        compose.onNodeWithTag("drawing-text-save").assertDoesNotExist()
        field.performTextInput("突破位")
        field.performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) } }
        field.performTextInput("MCL")
        field.performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        field.assertDoesNotExist()
        val saved = drawings.drawings.single()
        assertEquals("突破位\nMCL", saved.text)
        compose.runOnIdle { drawings.openText(saved.id) }
        field.performTextReplacement("撤销")
        field.performKeyInput { pressKey(Key.Escape) }
        compose.waitForIdle()
        assertEquals(saved, drawings.drawings.single())
        compose.runOnIdle { drawings.openText(saved.id) }
        field.performTextReplacement("支撑位")
        clickChart(.2f, .75f)
        field.assertDoesNotExist()
        assertEquals(saved.copy(text = "支撑位"), drawings.drawings.single())
    }

    @Test fun hideAndCursorControlsReachTheChart() {
        show()
        compose.onNodeWithTag("drawing-cursor-menu").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawing-cursor-ARROW").performClick()
        compose.waitForIdle()
        assertEquals(ChartCursor.ARROW, drawings.cursor)
        compose.onNodeWithTag("drawing-hide-menu").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawing-hide-trading").performClick()
        compose.waitForIdle()
        assertTrue(drawings.hideTrading)
    }

    /** A dropdown menu sizes itself from its content's intrinsic measurements, which the picker has to answer. */
    @Test fun iconPickerOpensSwitchesTabsAndArmsTheChosenGlyph() {
        show()
        compose.onNodeWithTag("drawing-group-ICON-menu").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("icon-0-0").assertExists("the picker opens on the emoji tab")
        compose.onNodeWithTag("icon-tab-2").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("icon-2-0").performClick()
        compose.waitForIdle()
        assertEquals(DrawingTool.ICON, drawings.tool)
        compose.onNodeWithTag("icon-2-0").assertDoesNotExist()
        clickChart(.5f, .5f)
        assertEquals("★", drawings.drawings.single().glyph)
    }

    @Test fun takesAScreenshotOfTheToolbarAndAFlyout() {
        show()
        compose.onNodeWithTag("drawing-group-FIB-menu").performClick()
        compose.waitForIdle()
        val folder = File("../artifacts/drawing-gallery").also { it.mkdirs() }
        ImageIO.write(compose.onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(folder, "toolbar.png"))
        ImageIO.write(compose.onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(folder, "flyout.png"))
    }
}
