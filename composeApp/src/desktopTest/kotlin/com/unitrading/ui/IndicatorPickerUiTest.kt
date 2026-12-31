package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.MemorySnapshotStore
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

    private fun ComposeUiTest.openTouchPicker(tablet: Boolean = false) {
        setContent {
            CompositionLocalProvider(
                LocalChartPlatform provides if (tablet) ChartPlatform.IOS else ChartPlatform.ANDROID,
                LocalTabletWorkspace provides tablet,
                LocalPhonePanel provides !tablet,
            ) {
                TradingTheme { IndicatorPickerDialog(chart, library) {} }
            }
        }
        onNodeWithText("指标", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("indicator-section-favorites").assertIsSelected()
    }

    @Test fun phoneCanPasteCompileAndPersistWithoutASeparateSave() = runDesktopComposeUiTest(width = 360, height = 640) {
        openTouchPicker()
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
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme { IndicatorPickerDialog(chart, library) {} }
                }
            }
            onNodeWithText("指标库", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("indicator-section-mine").assertIsSelected()
            val search = onNodeWithTag("indicator-search")
            search.performTextReplacement("chart HEL")
            onNodeWithTag("indicator-pick-mine-${saved.id}").assertTextContains("Chart helper").performClick()
            onNodeWithTag("indicator-item-more-mine-${saved.id}").performClick()
            onNodeWithTag("indicator-add-again").performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 2 }
            assertEquals(2, chart.settings.value.indicators.map { it.id }.distinct().size)
            onNodeWithTag("indicator-item-more-mine-${saved.id}").performClick()
            onNodeWithTag("delete-saved-pine-${saved.id}").performClick()
            assertEquals(saved.id, library.settings.value.scripts.single().id)
            onNodeWithTag("indicator-delete-confirm").performClick()
            waitUntil(timeoutMillis = 5_000) { library.settings.value.scripts.isEmpty() }
            assertTrue(IndicatorLibrary(store).settings.value.scripts.isEmpty())
            assertEquals(listOf(source, source), chart.settings.value.indicators.map { it.pineSource })

            val supertrend = "add-bundled-pine-supertrend"
            // The search spans every collection. Verify each result's source in its metadata.
            onNodeWithTag("indicator-section-built-in").performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
            search.performTextReplacement("supertrend")
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(supertrend).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("indicator-pick-pack-supertrend").assertTextContains("内置指标", substring = true)
            onNodeWithTag("indicator-pine-add-source").assertDoesNotExist()
            onNodeWithTag("favorite-bundled-pine-supertrend").performClick()
            waitUntil(timeoutMillis = 5_000) { "supertrend" in library.settings.value.bundledPineFavorites }
            onNodeWithTag(supertrend).performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 3 }
            assertTrue(chart.settings.value.indicators.last().pineSource.orEmpty().contains("ta.supertrend("))
            assertTrue(library.settings.value.scripts.isEmpty())

            search.performTextReplacement("FVG IFVG")
            onNodeWithTag("indicator-pick-pack-fvg-mtf-v6").assertIsDisplayed()
                .assertTextContains("开源 Pine", substring = true).assertTextContains("公允价值缺口", substring = true)
            onNodeWithTag("indicator-section-pine").performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
            search.performTextReplacement("fvg ifvg")
            onNodeWithTag("add-bundled-pine-fvg-mtf-v6").performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 4 }
            assertEquals("FVG IFVG", chart.settings.value.indicators.last().indicatorTitle())
            search.performTextReplacement("smt")
            onNodeWithTag("add-bundled-pine-smt-divergence").assertDoesNotExist()
            search.performTextReplacement("QQE MOD")
            onNodeWithTag("indicator-pick-pack-community-tpuw4muw")
                .assertTextContains("开源 Pine", substring = true).assertTextContains("QQE", substring = true)
            onNodeWithTag("add-bundled-pine-community-tpuw4muw").performClick()
            waitUntil(timeoutMillis = 5_000) { chart.settings.value.indicators.size == 5 }
            assertEquals("QQE MOD", chart.settings.value.indicators.last().indicatorTitle())
            search.performTextReplacement("")
            onNodeWithTag("indicator-section-favorites").performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
            onNodeWithTag(supertrend).assertIsDisplayed()
            onNodeWithTag("add-bundled-pine-fvg-mtf-v6").assertDoesNotExist()
        }

    @Test fun tabletShowsCategoriesBesideTheCatalogAndStarsAreReusable() = runDesktopComposeUiTest(width = 900, height = 690) {
        openTouchPicker(tablet = true)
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
        openTouchPicker()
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
