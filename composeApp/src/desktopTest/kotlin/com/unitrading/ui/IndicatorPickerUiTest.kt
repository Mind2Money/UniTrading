package com.unitrading.ui

import androidx.compose.ui.test.*
import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.MemorySnapshotStore
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class IndicatorPickerUiTest {
    private val store = MemorySnapshotStore()
    private val chart = IndicatorController(store)
    private val library = IndicatorLibrary(store)
    private val source = "//@version=6\nindicator(\"Chart helper\", overlay=true)\nplot(close)"

    private fun ComposeUiTest.openPicker() {
        setContent { TradingTheme { IndicatorPickerDialog(chart, library) { } } }
        onNodeWithText("指标", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("indicator-section-favorites").assertIsSelected()
    }

    @Test fun phoneCanPasteCompileAndPersistWithoutASeparateSave() = runDesktopComposeUiTest(width = 360, height = 640) {
        openPicker()
        onNodeWithTag("indicator-section-pine").performClick().assertIsSelected()
        onNodeWithTag("indicator-pine-import").assertIsDisplayed()
        val editor = onNodeWithTag("indicator-pine-add-source")
        editor.performTextInput(source.replace("plot(close)", "plot("))
        onNodeWithTag("indicator-pine-add").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-picker-error").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(IndicatorController(store).settings.value.indicators.isEmpty())
        editor.performTextReplacement(source)
        onNodeWithTag("indicator-pine-add").performClick()
        waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 1 }
        assertEquals(source, IndicatorController(store).settings.value.indicators.single().pineSource)
        assertEquals(source, IndicatorLibrary(store).settings.value.scripts.single().source)
    }

    @Test fun tabletShowsCategoriesBesideTheCatalogAndStarsAreReusable() = runDesktopComposeUiTest(width = 900, height = 690) {
        openPicker()
        onNodeWithTag("indicator-section-built-in").performClick()
        onNodeWithTag("indicator-search").performTextInput("MACD")
        val macd = onNodeWithTag("add-indicator-MACD").assertIsDisplayed()
        assertTrue(onNodeWithTag("indicator-section-built-in").fetchSemanticsNode().boundsInRoot.right <
            macd.fetchSemanticsNode().boundsInRoot.left)
        onNodeWithTag("favorite-indicator-MACD").performClick()
        onNodeWithTag("indicator-section-favorites").performClick()
        onNodeWithTag("indicator-search").performTextInput("MACD")
        onNodeWithTag("add-indicator-MACD").performClick()
        waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 1 }
        assertEquals("MACD", chart.settings.value.indicators.single().kind.name)
    }

    @Test fun phoneInstallsAPineLibraryAndAddsAnIndicatorThatImportsIt() = runDesktopComposeUiTest(width = 360, height = 640) {
        openPicker()
        onNodeWithTag("indicator-section-pine-library").performClick().assertIsSelected()
        val path = "Test/Levels/1"
        val module = "//@version=6\nlibrary(\"Levels\")\nexport level(float price) => price + 1"
        onNodeWithTag("pine-library-path").performTextInput(path)
        onNodeWithTag("pine-library-source").performTextInput(module)
        onNodeWithTag("install-pine-library").performClick()
        waitUntil(timeoutMillis = 5_000) { library.settings.value.pineLibraries[path] == module }
        onNodeWithTag("indicator-section-pine").performClick().assertIsSelected()
        val indicator = source.replace("plot(close)", "import $path\nplot(Levels.level(close))")
        onNodeWithTag("indicator-pine-add-source").performTextInput(indicator)
        onNodeWithTag("indicator-pine-add").performClick()
        waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 1 }
        assertEquals(indicator, IndicatorController(store).settings.value.indicators.single().pineSource)
        assertEquals(module, IndicatorLibrary(store).settings.value.pineLibraries[path])
    }
}
