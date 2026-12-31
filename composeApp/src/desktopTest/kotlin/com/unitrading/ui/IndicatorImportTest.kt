package com.unitrading.ui

import androidx.compose.ui.test.*
import com.unitrading.app.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class IndicatorImportTest {
    private val store = MemorySnapshotStore()
    private val controller = IndicatorController(store)
    private val library = controller.pineLibrary
    private val language = UiLanguage.CHINESE
    private val source = "//@version=6\nindicator(\"Range\")\nplot(high - low)"

    @Test fun pasteKeepsInvalidDraftAndCanSaveWithoutAdding() = runDesktopComposeUiTest(width = 800, height = 650) {
        var saved: String? = null
        setContent {
            TradingTheme {
                IndicatorImportPanel(controller, library, false, "", null, {}) { saved = it }
            }
        }
        onNodeWithTag("indicator-import-paste-tab").performClick()
        val editor = onNodeWithTag("indicator-pine-add-source")
        val invalid = source.dropLast(1)
        editor.performTextInput(invalid)
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("indicator-picker-error").fetchSemanticsNodes().isNotEmpty() }
        editor.assertTextEquals(invalid)
        onNodeWithTag("indicator-pine-add").assertIsNotEnabled()
        assertTrue(library.settings.value.scripts.isEmpty())
        editor.performTextReplacement(source)
        onNodeWithTag("indicator-import-apply").assertIsOn().performClick().assertIsOff()
        onNodeWithTag("indicator-pine-add").performClick()
        waitUntil(timeoutMillis = 5_000) { saved != null }
        val restored = IndicatorLibrary(store)
        assertEquals(source, restored.settings.value.scripts.single().source)
        assertEquals("paste", restored.shelf.state.value.origins[saved])
        assertTrue(restored.shelf.state.value.recent.isEmpty())
        assertTrue(IndicatorController(store).settings.value.indicators.isEmpty())
    }

    @Test fun batchChecksEverythingBeforeSavingAndPreservesBothSameTitleSources() = runBlocking {
        val draft = ImportDraft(false)
        val other = source.replace("high - low", "close - open")
        draft.receive(listOf(PineImportFile("a.pine", source), PineImportFile("b.txt", other.dropLast(1))))
        draft.submit(controller, library, language, null) { fail("Invalid batch should stay open") }
        assertNotNull(draft.error)
        assertEquals(2, draft.files.size)
        assertTrue(library.settings.value.scripts.isEmpty())
        assertTrue(controller.settings.value.indicators.isEmpty())
        draft.change(1, draft.files.last().copy(text = other))
        submitSuccessfully(draft)
        val scripts = library.settings.value.scripts
        assertEquals(setOf("Range", "Range (2)"), scripts.map { it.title }.toSet())
        assertEquals(listOf(source, other), controller.settings.value.indicators.map { it.pineSource })
        assertEquals(scripts.associate { it.id to "file" }, library.shelf.state.value.origins)
        assertEquals(scripts.map { "mine-${it.id}" }.toSet(), library.shelf.state.value.recent.keys)
    }

    @Test fun missingDependencyCanBeInstalledAndOriginalDraftRetried() = runBlocking {
        val path = "Test/RangeTools/1"
        val draft = ImportDraft(false, pasteFirst = true)
        draft.edit("//@version=6\nindicator(\"Test\")\nimport $path as tools\nplot(tools.rangeOf(high, low))")
        val failure = inspectImport(draft.editor, library, false, "", language)
        assertEquals(path, failure.missing)
        val dependency = ImportDraft(true, path, pasteFirst = true)
        dependency.edit("//@version=6\nlibrary(\"RangeTools\")\nexport rangeOf(float h, float l) => h - l")
        assertEquals(path, submitSuccessfully(dependency))
        assertEquals(dependency.editor.text, library.settings.value.pineLibraries[path])
        assertTrue(controller.settings.value.indicators.isEmpty())
        submitSuccessfully(draft)
        assertEquals(draft.editor.text, controller.settings.value.indicators.single().pineSource)
    }

    @Test fun v5RequiresReviewAndDoesNotOverwriteOnFailedConversion() = runBlocking {
        val draft = ImportDraft(false, pasteFirst = true)
        val original = source.replace("version=6", "version=5")
        draft.edit(original.dropLast(1))
        assertFailsWith<com.unitrading.chart.pine.PineException> { draft.convert(0, library, language) }
        assertEquals(original.dropLast(1), draft.editor.text)
        draft.edit(original)
        draft.submit(controller, library, language, null) { fail("Unreviewed v5 was saved") }
        assertNotNull(draft.error)
        draft.convert(0, library, language)
        assertEquals(original, draft.editor.original)
        assertEquals(source, draft.editor.text)
        assertTrue(library.settings.value.scripts.isEmpty())
        submitSuccessfully(draft)
        assertEquals(source, library.settings.value.scripts.single().source)
    }

    private suspend fun submitSuccessfully(draft: ImportDraft): String {
        var id: String? = null
        draft.submit(controller, library, language, null) { id = it }
        assertNull(draft.error)
        return assertNotNull(id)
    }
}
