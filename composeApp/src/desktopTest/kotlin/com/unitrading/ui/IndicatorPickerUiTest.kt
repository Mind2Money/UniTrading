package com.unitrading.ui

import androidx.compose.ui.test.*
import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.indicatorTitle
import kotlinx.coroutines.runBlocking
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

    @Test fun nativeVolumeCanBeAddedAndFavoritedWithoutLoadingPine() = runDesktopComposeUiTest(width = 780, height = 660) {
        openPicker()
        onNodeWithTag("indicator-section-built-in").performClick()
        onNodeWithTag("indicator-search").performTextReplacement("VOL")
        onNodeWithTag("add-native-volume").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.singleOrNull()?.kind == IndicatorKind.VOLUME }
        onNodeWithTag("favorite-native-volume").performClick()
        waitUntil(timeoutMillis = 5_000) { IndicatorKind.VOLUME in library.settings.value.favorites }
        onNodeWithTag("indicator-section-favorites").performClick()
        onNodeWithTag("add-native-volume").assertIsDisplayed().performClick()
        waitForIdle()
        val restored = IndicatorController(store).settings.value.indicators.single()
        assertEquals(IndicatorKind.VOLUME, restored.kind)
        assertEquals(null, restored.pineSource)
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

    @Test fun searchFindsOfficialAndSuppliedSourcesAndDeletionOnlyRemovesTheSavedCopy() =
        runDesktopComposeUiTest(width = 780, height = 660) {
            runBlocking { assertEquals(null, library.addPine(chart, source)) }
            val saved = library.settings.value.scripts.single()
            openPicker()
            onNodeWithTag("indicator-section-pine").performClick()
            val search = onNodeWithTag("indicator-search")
            search.performTextReplacement("chart HEL")
            onNodeWithTag("add-saved-pine-${saved.id}").assertTextContains("Chart helper").performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 2 }
            onNodeWithTag("delete-saved-pine-${saved.id}").performClick()
            waitUntil(timeoutMillis = 5_000) { library.settings.value.scripts.isEmpty() }
            assertTrue(IndicatorLibrary(store).settings.value.scripts.isEmpty())
            assertEquals(listOf(source, source), chart.settings.value.indicators.map { it.pineSource })

            val supertrend = "add-bundled-pine-supertrend"
            search.performTextReplacement("supertrend")
            onNodeWithTag(supertrend).assertDoesNotExist()
            onNodeWithTag("indicator-section-built-in").performClick()
            search.performTextReplacement("supertrend")
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(supertrend).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("indicator-pine-add-source").assertDoesNotExist()
            onNodeWithTag("favorite-bundled-pine-supertrend").performClick()
            waitUntil(timeoutMillis = 5_000) { "supertrend" in library.settings.value.bundledPineFavorites }
            onNodeWithTag(supertrend).performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 3 }
            assertTrue(chart.settings.value.indicators.last().pineSource.orEmpty().contains("ta.supertrend("))
            assertTrue(library.settings.value.scripts.isEmpty())

            search.performTextReplacement("FVG IFVG")
            onNodeWithTag("add-bundled-pine-fvg-mtf-v6").assertDoesNotExist()
            onNodeWithTag("indicator-section-pine").performClick()
            search.performTextReplacement("fvg ifvg")
            onNodeWithText("随附指标").assertIsDisplayed()
            onNodeWithTag("add-bundled-pine-fvg-mtf-v6").assertTextContains("FVG IFVG").performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 4 }
            assertEquals("FVG IFVG", chart.settings.value.indicators.last().indicatorTitle())
            search.performTextReplacement("smt")
            onNodeWithTag("add-bundled-pine-smt-divergence").assertDoesNotExist()
            search.performTextReplacement("QQE MOD")
            onNodeWithTag("add-bundled-pine-community-tpuw4muw").assertTextContains("QQE MOD").performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 5 }
            assertEquals("QQE MOD", chart.settings.value.indicators.last().indicatorTitle())
            onNodeWithTag("indicator-section-favorites").performClick()
            search.performTextReplacement("supertrend")
            onNodeWithTag(supertrend).assertIsDisplayed()
        }

    @Test fun tabletShowsCategoriesBesideTheCatalogAndStarsAreReusable() = runDesktopComposeUiTest(width = 900, height = 690) {
        openPicker()
        onNodeWithTag("indicator-section-built-in").performClick()
        onNodeWithTag("indicator-search").performTextInput("MACD")
        val id = "moving-average-convergence-divergence"
        val tag = "add-bundled-pine-$id"
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        val macd = onNodeWithTag(tag).assertIsDisplayed()
        onNodeWithTag("add-indicator-MACD").assertDoesNotExist()
        assertTrue(onNodeWithTag("indicator-section-built-in").fetchSemanticsNode().boundsInRoot.right <
            macd.fetchSemanticsNode().boundsInRoot.left)
        onNodeWithTag("favorite-bundled-pine-$id").performClick()
        waitUntil(timeoutMillis = 5_000) { id in library.settings.value.bundledPineFavorites }
        onNodeWithTag("indicator-section-favorites").performClick()
        onNodeWithTag("indicator-search").performTextInput("MACD")
        onNodeWithTag(tag).performClick()
        waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 1 }
        assertEquals("Moving average convergence divergence", chart.settings.value.indicators.single().indicatorTitle())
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
