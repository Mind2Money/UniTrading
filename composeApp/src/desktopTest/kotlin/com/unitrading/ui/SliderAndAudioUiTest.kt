package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.chart.IndicatorInterval
import com.unitrading.chart.drawing.*
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import kotlin.test.*
import kotlin.math.roundToInt

@OptIn(ExperimentalTestApi::class)
class SliderAndAudioUiTest {
    @Test fun volumeTracksDragsAndEditsButCancelDoesNotPersist() = runDesktopComposeUiTest(width = 560, height = 720) {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        var closed by mutableStateOf(false)
        setContent { TradingTheme {
            if (!closed) FillAudioSettings(controller, controller.preferences.value, false) { closed = true }
        } }
        val field = onNodeWithTag("fill-volume-value")
        val slider = onNodeWithTag("fill-volume")
        field.assertTextContains("100")
        slider.performTouchInput { click(center) }
        field.assertTextContains("50")
        field.performTextReplacement("0")
        assertEquals(0f, slider.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current)
        field.performTextReplacement("125")
        field.assertTextContains("100")
        field.performTextReplacement("42")
        onNodeWithTag("fill-mode-CUSTOM").performClick()
        field.assertTextContains("42")
        onNodeWithText("取消").performClick()
        runOnIdle {
            assertTrue(closed)
            assertEquals(TradingPreferences(), TradingPreferencesController(store).preferences.value)
        }
    }

    @Test fun visibilityRangeRemainsEditableAndRespectsDisabledRows() = runDesktopComposeUiTest(width = 640, height = 800) {
        var draft by mutableStateOf(IndicatorVisibilityDraft())
        var editorWidth by mutableStateOf(560)
        setContent { TradingTheme {
            Box(Modifier.width(editorWidth.dp)) { IndicatorVisibilityEditor(draft, true) { draft = it } }
        } }
        val tag = "indicator-visibility-minutes"
        val start = onNodeWithTag("$tag-from")
        val end = onNodeWithTag("$tag-through")
        val slider = onNodeWithTag("$tag-slider")
        start.performTextReplacement("5")
        end.performTextReplacement("45")
        slider.performMouseInput {
            val x = 8f + (width - 16f) * 4f / 58f
            moveTo(Offset(x, centerY))
            press()
            moveTo(Offset(width * .20f, centerY))
            moveTo(Offset(width * .34f, centerY))
            release()
        }
        runOnIdle {
            val range = draft.intervals.getValue(IndicatorInterval.MINUTES)
            assertTrue(range.from.toInt() in 6..44, "Only the lower handle should move right: $range")
            assertEquals("45", range.through)
            editorWidth = 320
        }
        start.assertTextContains(draft.intervals.getValue(IndicatorInterval.MINUTES).from)
        end.performTextClearance()
        slider.assertIsDisplayed()
        runOnIdle { assertNull(draft.intervals.getValue(IndicatorInterval.MINUTES).value(IndicatorInterval.MINUTES)?.through) }
        onNodeWithTag(tag).performClick()
        start.assertIsNotEnabled()
        end.assertIsNotEnabled()
        runOnIdle { assertFalse(draft.intervals.getValue(IndicatorInterval.MINUTES).enabled) }
    }

    @Test fun floatingFillOpacityKeepsOneUndoPerDragAndAcceptsPercent() = runDesktopComposeUiTest(width = 860, height = 750) {
        val drawings = ChartDrawings(DrawingLibrary(MemorySnapshotStore(), Dispatchers.Unconfined))
        drawings.bind("DEMO")
        val point = DrawingPoint(1_800_000_000_000, 81.0)
        drawings.addHorizontalLine(point)
        val id = drawings.drawings.single().id
        val original = newDrawing(DrawingTool.RECTANGLE, id, listOf(point, DrawingPoint(point.timeMs + 60_000L, 83.0)))
        drawings.update(original)
        drawings.select(id)
        setContent { TradingTheme { DrawingFloatingBar(drawings) } }
        onNodeWithTag("drawing-bar-fill").performClick()
        onNodeWithTag("drawing-bar-fill-opacity").performMouseInput {
            moveTo(Offset(8f + (width - 16f) * original.style.fillAlpha, centerY))
            press()
            moveTo(center)
            moveTo(Offset(width * .8f, centerY))
            release()
        }
        val opacity = runOnIdle { drawings.drawings.single().style.fillAlpha }
        assertTrue(opacity > original.style.fillAlpha && opacity < 1f, "After drag $opacity")
        val field = onNodeWithTag("drawing-bar-fill-opacity-value")
        field.assertTextContains((opacity * 100).roundToInt().toString())
        runOnIdle {
            drawings.undo()
            assertEquals(original, drawings.drawings.single())
        }
        field.performTextReplacement("37")
        runOnIdle { assertEquals(.37f, drawings.drawings.single().style.fillAlpha, .0001f) }
    }
}
