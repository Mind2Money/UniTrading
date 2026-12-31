package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.LICENSED_PINE
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class IndicatorShelfTest {
    private val store = MemorySnapshotStore()
    private val library = IndicatorLibrary(store)
    private val example = "//@version=6\nindicator(\"Test shelf\", overlay=true)\nplot(close)"

    @Test fun pinnedAndRenamedSourcesSurviveRestartWithoutEditingPine() = runBlocking {
        assertNull(library.savePine(example))
        val id = library.settings.value.scripts.single().id
        assertTrue(library.describeScript(id, "paste", "Test renamed"))
        assertTrue(library.shelf.pin("mine-$id"))
        assertTrue(library.shelf.used("mine-$id"))
        assertNull(library.savePine(example.replace("Test shelf", "Second")))
        val saved = IndicatorLibrary(store)
        val catalog = IndicatorCatalog(saved.settings.value, saved.shelf.state.value, emptyList(),
            emptyList(), emptyList(), emptyMap(), false)
        val first = catalog.browse(IndicatorTab.MINE, "", "", 0).second.first()
        assertTrue(first.pinned)
        assertEquals("Test renamed", first.title)
        assertEquals("我创建的", first.origin)
        assertEquals(example, first.saved?.source)
        assertEquals(first, catalog.browse(IndicatorTab.RECENT, "", "", 0).second.single())
        assertEquals(first, catalog.browse(IndicatorTab.BUILTIN, "TEST_RENAMED", "", 0).second.single())
        assertEquals("已导入", catalog.browse(IndicatorTab.MINE, "", "已导入", 0).second.single().origin)
    }

    @Test fun privateCommunityEntriesRequireTheCurrentSessionListing() = runBlocking {
        assertNotNull(library.savePine(LICENSED_PINE + "17"))
        assertTrue(library.shelf.saveReference(17, true))
        assertTrue(library.shelf.favoriteReference(17))
        val state = IndicatorLibrary(store).shelf.state.value
        fun catalog(entries: List<Listing>) = IndicatorCatalog(library.settings.value, state, emptyList(),
            entries, emptyList(), emptyMap(), false)
        assertTrue(catalog(emptyList()).browse(IndicatorTab.MINE, "", "", 0).second.isEmpty())
        val item = Listing(17, "A", false, "invite", "Author")
        val available = catalog(listOf(item))
        val entry = available.browse(IndicatorTab.MINE, "", "", 0).second.single()
        assertTrue(entry.favorite && entry.locked)
        assertNull(entry.saved)
        assertTrue(library.settings.value.scripts.isEmpty())
        assertFalse(catalog(listOf(item.copy(allowed = true))).browse(IndicatorTab.MINE, "", "", 0).second.single().locked)
    }

    @Test fun chartEntriesKeepIndependentIdentifiersAndLinkedDependenciesAreKept() = runBlocking {
        val dependency = "Demo/Levels/1"
        val helper = "//@version=6\nlibrary(\"Levels\")\nexport level(float v) => v"
        assertNull(library.installPineLibrary(dependency, helper))
        val source = example.replace("plot(close)", "import $dependency\nplot(Levels.level(close))")
        val instances = listOf("first", "second").map { IndicatorConfig(it, IndicatorKind.PINE, pineSource = source) }
        assertNotNull(library.removePineLibrary(dependency, instances))
        assertNull(library.savePine(source))
        assertNotNull(library.removePineLibrary(dependency, emptyList()))
        val catalog = IndicatorCatalog(library.settings.value, library.shelf.state.value, emptyList(),
            emptyList(), instances, emptyMap(), true)
        val items = catalog.browse(IndicatorTab.CHART, "", "", 0).second
        assertEquals(listOf("first","second"), items.map { catalog.active(it)?.id })
        assertTrue(library.deleteSavedPine(library.settings.value.scripts.single().id))
        assertNull(library.removePineLibrary(dependency, emptyList()))
    }

    @Test fun saveOpenPineDoesNotAddOrDuplicateTheChartInstance() = runDesktopComposeUiTest(width = 1200, height = 790) {
        val chart = IndicatorController(store)
        setContent {
            CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingTheme { IndicatorPickerDialog(chart, library) {} }
            }
        }
        onNodeWithTag("indicator-section-pine").performClick()
        onNodeWithTag("indicator-search").performTextReplacement("FVG IFVG")
        val save = "indicator-save-pack-fvg-mtf-v6"
        waitUntil(timeoutMillis = 8000) { onAllNodesWithTag(save).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("indicator-theme").assertDoesNotExist()
        onNodeWithTag("indicator-preview").assertDoesNotExist()
        onNodeWithTag(save).assertIsNotSelected().performClick()
        waitUntil(timeoutMillis = 8000) { library.settings.value.scripts.size == 1 }
        val saved = library.settings.value.scripts.single()
        onNodeWithTag("indicator-search").assertTextContains("FVG IFVG")
        onNodeWithTag(save).assertIsSelected().assertTextContains("已保存").performClick()
        onNodeWithTag("indicator-section-mine").assertIsSelected()
        onNodeWithTag("indicator-pick-mine-${saved.id}").assertIsDisplayed().assertIsSelected()
        onNodeWithTag("indicator-save-mine-${saved.id}").assertDoesNotExist()
        assertFalse(saved.favorite)
        assertTrue(chart.settings.value.indicators.isEmpty())
        assertEquals(1, library.settings.value.scripts.size)
    }

    @Test fun shelfRemeasuresWhenSwitchingMonitorsWithoutResizingTheWindow() =
        runDesktopComposeUiTest(width = 1280, height = 900) {
            val chart = IndicatorController(store)
            var scale by mutableFloatStateOf(1.25f)
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP, LocalDensity provides Density(scale)) {
                    TradingTheme { IndicatorPickerDialog(chart, library) {} }
                }
            }
            fun bounds() = onNodeWithTag("indicator-picker").fetchSemanticsNode().boundsInRoot
            val initial = bounds()
            runOnIdle { scale = 2.25f }
            waitForIdle()
            assertNotEquals(initial, bounds())
            onNodeWithTag("indicator-section-built-in").performScrollTo().performClick()
            onNodeWithTag("indicator-catalog-results").performScrollToNode(hasTestTag("indicator-pick-volume"))
            onNodeWithTag("indicator-pick-volume").assertIsDisplayed().performClick()
            onNodeWithTag("indicator-catalog-results").assertIsDisplayed()
            onNodeWithTag("indicator-preview").assertDoesNotExist()
            onNodeWithTag("add-volume").assertIsDisplayed()
            onNodeWithTag("indicator-import-open").performClick()
            onNodeWithTag("indicator-import-back").performClick()
            runOnIdle { scale = 1.25f }
            waitForIdle()
            assertEquals(initial, bounds())
        }
}
