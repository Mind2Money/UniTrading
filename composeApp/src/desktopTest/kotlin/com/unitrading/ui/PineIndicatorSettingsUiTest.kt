package com.unitrading.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import com.unitrading.app.IndicatorController
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.compilePine
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class PineIndicatorSettingsUiTest {
    private val store = MemorySnapshotStore()
    private val controller = IndicatorController(store)
    private val edited = """//@version=6
indicator("Custom", overlay=false)
plot(close, "Close")"""

    private fun ComposeUiTest.render() {
        setContent {
            TradingTheme {
                var open by remember { mutableStateOf(false) }
                TextButton({ open = true }, Modifier.testTag("open-indicators")) { Text("图表指标") }
                if (open) IndicatorSettingsDialog(controller) { open = false }
            }
        }
        openIndicators()
    }

    private fun ComposeUiTest.openIndicators() = onNodeWithTag("open-indicators").performClick()
    private fun ComposeUiTest.addPine() = onNodeWithTag("add-indicator-PINE").performScrollTo().performClick()
    private fun ComposeUiTest.source(index: Int) = onNodeWithTag("indicator-pine-source-$index").performScrollTo()
    private fun ComposeUiTest.visibility(index: Int) = onNodeWithTag("indicator-visible-$index").performScrollTo()

    @Test fun pineScriptsCanBeEditedReorderedHiddenAndReopened() = runDesktopComposeUiTest(width = 360, height = 480) {
        render()
        addPine()
        source(0).assertTextContains(DEFAULT_PINE_SOURCE)
        addPine()
        source(1).performTextReplacement(edited)
        visibility(1).performClick().assertIsOff()

        // Use the same accessibility reorder action as the built-in indicators.
        onNodeWithTag("indicator-drag-1", useUnmergedTree = true).performScrollTo()
        val grip = onNode(hasAnyDescendant(hasTestTag("indicator-drag-1")) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions), useUnmergedTree = true)
        val moveUp = grip.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        runOnIdle { moveUp.action() }
        source(0).assertTextContains(edited)
        source(1).assertTextContains(DEFAULT_PINE_SOURCE)

        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val saved = IndicatorController(store).settings.value.indicators
        assertEquals(listOf(IndicatorKind.PINE, IndicatorKind.PINE), saved.map { it.kind })
        assertEquals(listOf(edited, DEFAULT_PINE_SOURCE), saved.map { it.pineSource })
        assertFalse(saved.first().visible)
        openIndicators()
        source(0).assertTextContains(edited)
        visibility(0).assertIsOff()
        visibility(1).assertIsOn()

        source(0).performTextReplacement(DEFAULT_PINE_SOURCE)
        onNodeWithTag("remove-indicator-1").performScrollTo().performClick()
        onNodeWithTag("indicators-cancel").performClick()
        assertEquals(saved, controller.settings.value.indicators)
        assertEquals(saved, IndicatorController(store).settings.value.indicators)
    }

    @Test fun syntaxAndUnsupportedApiErrorsIdentifyTheHiddenScriptWithoutSaving() = runDesktopComposeUiTest(width = 360, height = 360) {
        render()
        addPine()
        addPine()
        visibility(1).performClick().assertIsOff()

        fun reject(line: String, expectedText: String) {
            source(1).performTextReplacement("//@version=6\nindicator(\"Broken\")\n$line")
            onNodeWithTag("indicators-save").assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-pine-error").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("indicator-pine-error").assertIsDisplayed().assertTextContains("Pine 2 · 第 3 行：", substring = true)
                .assertTextContains(expectedText, substring = true)
            onNodeWithTag("indicators-save").assertIsNotEnabled()
            assertEquals(emptyList(), controller.settings.value.indicators)
            assertNull(store.read("indicators-v1"))
        }
        reject("plot(close", "未闭合")
        reject("plot(request.security(syminfo.tickerid, \"D\", close))", "request.security")
        onNodeWithTag("indicators-cancel").assertIsEnabled().performClick()
        onNodeWithTag("indicator-settings").assertDoesNotExist()
    }

    @Test fun anOversizedPasteLeavesTheSourceIntactAndBlankSourceCannotBeSaved() = runDesktopComposeUiTest(width = 360, height = 480) {
        render()
        addPine()
        source(0).performTextReplacement("x".repeat(MAX_PINE_SOURCE_LENGTH + 1))
        source(0).assertTextContains(DEFAULT_PINE_SOURCE)
        onNodeWithText("超长输入未应用", substring = true, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        source(0).performTextReplacement("")
        onNodeWithTag("indicators-save").assertIsNotEnabled()
        onNodeWithText("请输入 Pine 源码。", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun scalarInputsCanBeEditedValidatedSavedAndRestored() = runDesktopComposeUiTest(width = 480, height = 650) {
        val inputSource = """
            //@version=6
            indicator("Options", overlay=true)
            count = input.int(6, "Blocks", minval=1, maxval=10)
            show = input.bool(false, "Show signals")
            tint = input.color(color.rgb(194, 25, 25), "Tint")
            plot(show ? close : na, color=tint)
        """.trimIndent()
        val keys = compilePine(inputSource).inputs.associate { it.title to it.key }
        render()
        addPine()
        source(0).performTextReplacement(inputSource)
        val countTag = "pine-input-0-${keys.getValue("Blocks")}"
        val showTag = "pine-input-0-${keys.getValue("Show signals")}"
        val tintTag = "pine-input-0-${keys.getValue("Tint")}"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(countTag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(countTag).performScrollTo().performTextReplacement("11")
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-pine-error").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(countTag).performScrollTo().performTextReplacement("8")
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-pine-error").fetchSemanticsNodes().isEmpty() }
        onNodeWithTag(showTag).performScrollTo().performClick().assertIsOn()
        onNodeWithTag(tintTag).performScrollTo().performTextReplacement("#112233")
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        val saved = IndicatorController(store).settings.value.indicators.single()
        assertEquals(inputSource, saved.pineSource)
        assertEquals(mapOf(keys.getValue("Blocks") to "8", keys.getValue("Show signals") to "true", keys.getValue("Tint") to "#112233"), saved.pineInputs)
        openIndicators()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(countTag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(countTag).performScrollTo().assertTextContains("8")
        onNodeWithTag(showTag).performScrollTo().assertIsOn()
        onNodeWithTag(tintTag).performScrollTo().assertTextContains("#112233")
        onNodeWithTag("pine-input-reset-0").performScrollTo().performClick()
        onNodeWithTag(countTag).performScrollTo().assertTextContains("6")
    }

    @Test fun enumInputCanBeChangedAndRestored() = runDesktopComposeUiTest(width = 480, height = 650) {
        val inputSource = """
            //@version=6
            indicator("Enum")
            enum Direction
                Up = "上涨"
                Down = "下跌"
            selected = input.enum(Direction.Up, "方向")
            plot(selected == Direction.Up ? 1 : -1)
        """.trimIndent()
        val key = compilePine(inputSource).inputs.single().key
        val tag = "pine-input-0-$key"
        render()
        addPine()
        source(0).performTextReplacement(inputSource)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(tag).performScrollTo().assertTextContains("上涨").performClick()
        onNodeWithText("下跌").performClick()
        onNodeWithTag("indicators-save").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-settings").fetchSemanticsNodes().isEmpty() }
        assertEquals("Direction.Down", IndicatorController(store).settings.value.indicators.single().pineInputs[key])
        openIndicators()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(tag).performScrollTo().assertTextContains("下跌")
    }
}
