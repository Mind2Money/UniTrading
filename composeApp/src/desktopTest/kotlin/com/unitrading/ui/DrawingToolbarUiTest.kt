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

    @OptIn(ExperimentalTestApi::class)
    @Test fun zoneBarOffersIndependentStyleAndExtensionChanges() {
        show()
        compose.runOnIdle { drawings.chooseTool(DrawingTool.RECTANGLE) }
        clickChart(.22f, .42f)
        clickChart(.66f, .74f)
        compose.onNodeWithTag("zone-right").performClick()
        compose.onNodeWithTag("zone-middle").performClick()
        compose.onNodeWithTag("zone-preset-0").performClick()
        compose.runOnIdle {
            val zone = drawings.drawings.single()
            assertTrue(zone.style.extendRight && !zone.style.extendLeft && zone.style.showMiddle)
            assertEquals("Demand", zone.text)
            assertEquals(.15f, zone.style.fillAlpha, .001f)
        }
        compose.onNodeWithTag("zone-both").performClick()
        compose.runOnIdle { assertTrue(drawings.drawings.single().style.extendLeft) }
        compose.onNodeWithTag("zone-both").performClick()
        compose.runOnIdle { assertFalse(drawings.drawings.single().style.extendRight) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun textEditingKeepsDeleteAndBackspaceInsideTheField() {
        show()
        compose.runOnIdle { drawings.chooseTool(DrawingTool.RECTANGLE) }
        clickChart(.24f, .4f)
        clickChart(.68f, .8f)
        clickChart(.46f, .6f)
        val field = compose.onNodeWithTag("drawing-text")
        field.performTextInput("AB")
        field.performKeyInput { pressKey(Key.Backspace); pressKey(Key.Delete); pressKey(Key.Enter) }
        compose.runOnIdle { assertEquals("A", drawings.drawings.single().text) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun aSingleRepeatButtonKeepsThePlotClearUntilDrawingEnds() {
        show()
        compose.onAllNodesWithTag("drawing-keep", useUnmergedTree = true).assertCountEquals(1)
        val toggle = compose.onNodeWithTag("drawing-keep")
        toggle.assertIsNotSelected().performScrollTo().performClick()
        toggle.assertIsSelected()
        compose.onNodeWithTag("drawing-group-TREND").performScrollTo().performClick()
        repeat(2) {
            clickChart(.26f, .6f - it * .09f)
            clickChart(.59f, .36f - it * .09f)
            compose.onNodeWithTag("drawing-bar").assertDoesNotExist()
            assertEquals(it + 1, drawings.drawings.size)
            assertEquals(DrawingTool.TREND_LINE, drawings.tool)
        }
        compose.onNodeWithTag("trading-chart").performKeyInput { pressKey(Key.Escape) }
        compose.waitForIdle()
        assertNull(drawings.tool)
        toggle.assertIsSelected().performScrollTo().performClick()
        toggle.assertIsNotSelected()
        compose.onNodeWithTag("drawing-group-TREND").performScrollTo().performClick()
        clickChart(.30f, .62f)
        clickChart(.60f, .40f)
        assertNull(drawings.tool)
        assertEquals(3, drawings.drawings.size)
        compose.onNodeWithTag("drawing-bar").assertExists()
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

    @Test fun fibonacciFlyoutKeepsFavoritesSeparateFromToolSelection() {
        show()
        compose.onNodeWithTag("drawing-group-FIB-menu").performClick()
        compose.onNodeWithTag("drawing-group-FIB-flyout").assertIsDisplayed()
        compose.onNodeWithTag("drawing-favorite-FIB_RETRACEMENT").performClick()
        compose.runOnIdle {
            assertTrue(drawings.isFavorite(DrawingTool.FIB_RETRACEMENT))
            assertNull(drawings.tool)
        }
        compose.onNodeWithTag("drawing-tool-GANN_FAN").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-group-FIB-flyout").assertDoesNotExist()
        compose.runOnIdle { assertEquals(DrawingTool.GANN_FAN, drawings.tool) }
        compose.onNodeWithTag("favorite-FIB_RETRACEMENT").assertExists()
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
        field.performKeyInput { pressKey(Key.Enter) }
        field.performTextInput("MCL")
        field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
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

    @OptIn(ExperimentalTestApi::class)
    @Test fun dragTextBoxReflowsLiveAndSavesInlineWidthWithTheText() {
        show()
        compose.onNodeWithTag("drawing-group-ANNOTATION-menu").performClick()
        compose.onNodeWithTag("drawing-tool-TEXT_BOX").performScrollTo().performClick()
        val chart = compose.onNodeWithTag("trading-chart")
        chart.performMouseInput {
            moveTo(Offset(width * .21f, height * .32f))
            press()
            moveBy(Offset(185f, 10f))
            release()
        }
        val field = compose.onNodeWithTag("drawing-text")
        field.assertIsFocused()
        val first = "缺口是背景的核心！ Market structure and price levels"
        field.performTextInput(first)
        field.performKeyInput { pressKey(Key.Enter) }
        field.performTextInput("second")
        val before = field.fetchSemanticsNode().size
        val grip = compose.onNodeWithTag("drawing-text-resize")
        grip.performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(-28f, 0f))
            moveBy(Offset(-72f, 0f))
            release()
        }
        compose.waitForIdle()
        val after = field.fetchSemanticsNode().size
        assertTrue(after.width < before.width - 50, "width $before to $after")
        assertTrue(after.height > before.height, "soft wrapping $before to $after")
        field.assertIsFocused().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
        compose.waitForIdle()
        field.assertDoesNotExist()
        val saved = drawings.drawings.single()
        assertEquals(DrawingTool.TEXT_BOX, saved.tool)
        assertEquals("$first\nsecond", saved.text)
        assertTrue(saved.param("textWidth") in 80.0..200.0)
        compose.runOnIdle { drawings.undo() }
        assertTrue(drawings.drawings.isEmpty())
        compose.runOnIdle { drawings.redo() }
        assertEquals(saved, drawings.drawings.single())
        compose.runOnIdle { drawings.openSettings(saved.id) }
        compose.onNodeWithTag("settings-text-border").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-settings-tab-1").performClick()
        compose.onNodeWithTag("settings-paragraph-CENTER").performScrollTo().performClick()
        compose.onNodeWithTag("settings-face-MONO").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        val styled = drawings.drawings.single()
        assertFalse(styled.style.textBorder)
        assertEquals("CENTER", styled.style.paragraph.align.name)
        assertEquals("MONO", styled.style.paragraph.font.name)
        assertEquals(saved.params, styled.params)
    }

    @Test fun horizontalLineQuickCaptionCanBeRepositionedAndUndone() {
        show()
        compose.runOnIdle { drawings.chooseTool(DrawingTool.HORIZONTAL_LINE) }
        clickChart(.42f, .55f)
        val original = drawings.drawings.single()
        compose.waitUntil(timeoutMillis = 10_000) { compose.onAllNodesWithTag("bar-captions-false-1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("bar-captions-false-1").performClick()
        val marked = drawings.drawings.single()
        assertEquals("PDL", marked.text)
        assertEquals(8, marked.style.rayCaptionSlot)
        assertEquals(original.points, marked.points)
        compose.runOnIdle { drawings.openSettings(marked.id) }
        compose.onNodeWithTag("drawing-settings-tab-1").performClick()
        compose.onNodeWithTag("settings-text-insert-price").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-align-0").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.runOnIdle {
            assertEquals("PDL{{price}}", drawings.drawings.single().text)
            assertEquals(0, drawings.drawings.single().style.rayCaptionSlot)
            drawings.undo()
            assertEquals(marked, drawings.drawings.single())
            drawings.undo()
            assertEquals(original, drawings.drawings.single())
        }
    }

    @Test fun rayLabelPositionSavesAndCanBeResetFromTextTab() {
        show()
        compose.runOnIdle { drawings.chooseTool(DrawingTool.HORIZONTAL_RAY) }
        clickChart(.42f, .55f)
        val ray = drawings.drawings.single()
        fun settings() {
            compose.runOnIdle { drawings.openSettings(ray.id) }
            compose.onNodeWithTag("drawing-settings-tab-1").performClick()
        }
        settings()
        compose.onNodeWithTag("settings-text").performScrollTo().performTextReplacement("PDH")
        compose.onNodeWithTag("drawing-align-8").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        val saved = drawings.drawings.single()
        assertEquals("PDH", saved.text)
        assertEquals(8, saved.style.rayCaptionSlot)
        assertEquals(ray.points, saved.points)
        settings()
        compose.onNodeWithTag("drawing-align-auto").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        assertEquals(ray.copy(text = "PDH"), drawings.drawings.single())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun rectangleCaptionShowsWhileTypingAndThroughSettings() {
        show()
        compose.runOnIdle { drawings.chooseTool(DrawingTool.RECTANGLE) }
        clickChart(.32f, .35f)
        clickChart(.75f, .72f)
        clickChart(.535f, .535f)
        compose.onNodeWithTag("drawing-settings").assertDoesNotExist()
        compose.onNodeWithTag("drawing-text-save").assertDoesNotExist()
        val field = compose.onNodeWithTag("drawing-text")
        field.assertIsDisplayed().assertIsFocused().performTextInput("突破区域")
        field.assertTextContains("突破区域").performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals("突破区域", drawings.drawings.single().text)
        compose.onNodeWithTag("drawing-bar-settings").performClick()
        compose.onNodeWithTag("drawing-settings-tab-1").performClick()
        val settings = compose.onNodeWithTag("settings-text").performScrollTo()
        settings.assertTextContains("突破区域").performTextReplacement("回踩区域")
        settings.assertTextContains("回踩区域")
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        assertEquals("回踩区域", drawings.drawings.single().text)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun aNewNoteTakesKeyboardInputWithoutAnyDialog() {
        show()
        compose.runOnIdle { drawings.chooseTool(DrawingTool.NOTE) }
        clickChart(.44f, .53f)
        val field = compose.onNodeWithTag("drawing-text")
        field.assertIsDisplayed().assertIsFocused()
        compose.onNodeWithTag("drawing-text-save").assertDoesNotExist()
        field.performTextInput("留意此处")
        field.performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals("留意此处", drawings.drawings.single().text)
        field.assertDoesNotExist()
        clickChart(.44f, .53f)
        field.assertIsFocused().performTextReplacement("不要保存")
        field.performKeyInput { pressKey(Key.Escape) }
        compose.waitForIdle()
        assertEquals("留意此处", drawings.drawings.single().text)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun aPathEndsOnSecondaryClickWithoutAlsoOpeningTheChartMenu() {
        show()
        compose.runOnIdle { drawings.chooseTool(DrawingTool.PATH) }
        clickChart(.30f, .42f)
        clickChart(.47f, .65f)
        clickChart(.58f, .42f)
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput {
            moveTo(Offset(size.width * .68f, size.height * .6f))
            press(MouseButton.Secondary)
            release(MouseButton.Secondary)
        }
        compose.waitForIdle()
        assertEquals(3, drawings.drawings.single().points.size)
        assertNull(drawings.draft)
        compose.onNodeWithTag("plot-reset").assertDoesNotExist()
        compose.onNodeWithTag("drawing-context-menu").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun eyeClickTogglesButHoldingKeepsTheOriginalVisibility() {
        show()
        compose.onNodeWithTag("drawing-peek").assertDoesNotExist()
        compose.onNodeWithTag("drawing-history").assertDoesNotExist()
        compose.onNodeWithTag("drawing-undo").assertExists()
        compose.onNodeWithTag("drawing-redo").assertExists()
        val eye = compose.onNodeWithTag("drawing-hide").performScrollTo()
        compose.runOnIdle { drawings.hideTrading = true }
        for (hidden in listOf(false, true)) {
            eye.performMouseInput { moveTo(center); press() }
            compose.mainClock.advanceTimeBy(600L)
            compose.waitUntil(timeoutMillis = 2_000L) { drawings.peek }
            compose.onNodeWithTag("drawing-hide-drawings").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(hidden, drawings.hideDrawings)
                assertFalse(drawings.hideIndicators)
                assertTrue(drawings.hideTrading)
            }
            eye.performMouseInput { release() }
            compose.runOnIdle {
                assertFalse(drawings.peek)
                assertEquals(hidden, drawings.hideDrawings)
                assertFalse(drawings.hideIndicators)
                assertTrue(drawings.hideTrading)
            }
            eye.performMouseInput { moveTo(center); press(); release() }
            compose.runOnIdle { assertEquals(!hidden, drawings.hideDrawings) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun leavingTheEyeCancelsWithoutToggling() {
        show()
        val eye = compose.onNodeWithTag("drawing-hide").performScrollTo()
        for (hold in listOf(false, true)) {
            eye.performMouseInput { moveTo(center); press() }
            if (hold) {
                compose.mainClock.advanceTimeBy(600L)
                compose.waitUntil(timeoutMillis = 2_000L) { drawings.peek }
            }
            eye.performMouseInput { moveBy(Offset(80f, 0f)); release() }
            compose.runOnIdle {
                assertFalse(drawings.peek)
                assertFalse(drawings.hideDrawings)
            }
        }
    }

    @Test fun visibilityMenuIndicatesPartialStateAndRestoresTheSelection() {
        runtime.chartPreferences.selectHistoryVisible(true)
        show()
        fun open() {
            compose.onNodeWithTag("drawing-hide-menu").performScrollTo().performClick()
            compose.onNodeWithText("图表可见性").assertExists()
        }
        fun item(tag: String) = compose.onNodeWithTag("drawing-hide-$tag")
        open()
        val rows = listOf("drawings" to "隐藏绘图", "indicators" to "隐藏指标", "trading" to "隐藏持仓",
            "history" to "隐藏交易记录", "alerts" to "隐藏警报", "all" to "隐藏所有")
        val tops = rows.map { (key, label) ->
            item(key).assertTextContains(label).assertIsOff().fetchSemanticsNode().boundsInRoot.top
        }
        assertTrue(tops.zipWithNext().all { (a, b) -> a < b })
        item("history").performClick()
        open()
        item("history").assertIsOn()
        item("all").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.ToggleableState, androidx.compose.ui.state.ToggleableState.Indeterminate
        )).performClick()
        open()
        rows.forEach { (key, _) -> item(key).assertIsOn() }
        item("all").performClick()
        open()
        item("history").assertIsOn()
        item("alerts").assertIsOff()
        item("trading").assertIsOff()
        item("history").performClick()
        compose.runOnIdle { assertFalse(drawings.anyHidden) }
    }

    @Test fun historyMenuFollowsTheSettingAndPersistsInBothDirections() {
        show()
        val prefs = runtime.chartPreferences
        fun open() = compose.onNodeWithTag("drawing-hide-menu").performScrollTo().performClick()
        val history = compose.onNodeWithTag("drawing-hide-history")
        val all = compose.onNodeWithTag("drawing-hide-all")
        open()
        history.assertIsOn().performClick()
        compose.waitUntil(5000) { prefs.preferences.value.showHistory }
        open()
        history.assertIsOff()
        all.performClick()
        compose.waitUntil(5000) { !prefs.preferences.value.showHistory }
        open()
        history.assertIsOn()
        all.assertIsOn().performClick()
        compose.waitUntil(5000) { prefs.preferences.value.showHistory }
        compose.runOnIdle { prefs.selectHistoryVisible(false) }
        open()
        history.assertIsOn()
        compose.runOnIdle { prefs.selectHistoryVisible(true) }
        history.assertIsOff().performClick()
        compose.waitUntil(5000) { !prefs.preferences.value.showHistory }
        assertFalse(prefs.historyVisible.value)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun drawingBarStaysCenteredUntilDraggedAndKeepsItsPosition() {
        show()
        fun line(x: Float, y: Float) {
            compose.runOnIdle { drawings.chooseTool(DrawingTool.TREND_LINE) }
            clickChart(x, y)
            clickChart(x + .16f, y - .12f)
        }
        line(.18f, .4f)
        val chart = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().boundsInRoot
        fun bar() = compose.onNodeWithTag("drawing-bar").fetchSemanticsNode().boundsInRoot
        val first = bar()
        assertEquals(chart.center.x, first.center.x, 1f)
        assertEquals(38f * .6f, chart.bottom - first.bottom, 1f)
        line(.56f, .56f)
        assertEquals(first, bar())
        compose.runOnIdle { drawings.selectMany(drawings.drawings.map { it.id }.toSet()) }
        compose.onNodeWithTag("drawing-group").performClick()
        compose.onNodeWithTag("drawing-ungroup").assertExists()
        val group = bar()
        assertEquals(chart.center.x, group.center.x, 1f)
        assertEquals(first.bottom, group.bottom, 1f)
        compose.onNodeWithTag("drawing-bar-grip").performMouseInput {
            moveTo(center)
            press()
            repeat(4) { moveBy(Offset(-12f, -14f)) }
            release()
        }
        val moved = bar()
        assertTrue(moved.left < group.left - 20 && moved.top < group.top - 20, "$group -> $moved")
        compose.runOnIdle {
            val saved = assertNotNull(drawings.editingBarPosition)
            assertEquals(moved.left - chart.left, saved.x * .6f, 1f)
            assertEquals(moved.top - chart.top, saved.y * .6f, 1f)
        }
        compose.onNodeWithTag("drawing-deselect").performClick()
        compose.onNodeWithTag("drawing-bar").assertDoesNotExist()
        compose.runOnIdle { drawings.select(drawings.drawings.first().id) }
        assertEquals(moved, bar())
        compose.onNodeWithTag("drawing-ungroup").performClick()
        assertEquals(moved.topLeft, bar().topLeft)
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
