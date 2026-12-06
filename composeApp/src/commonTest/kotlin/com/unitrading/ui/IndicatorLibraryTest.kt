package com.unitrading.ui

import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.IndicatorKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndicatorLibraryTest {
    private val source = "//@version=6\nindicator(\"中文指标\", overlay=true)\nplot(close)"

    @Test fun addsOnlyCompiledSourcesAndKeepsThemAvailableAfterRemoval() = runTest {
        val store = MemorySnapshotStore()
        val library = IndicatorLibrary(store)
        val chart = IndicatorController(store)
        assertTrue(library.addPine(chart, source.replace("plot(close)", "plot("))?.contains("第 3 行") == true)
        assertTrue(library.settings.value.scripts.isEmpty())
        assertTrue(chart.settings.value.indicators.isEmpty())
        assertNull(library.addPine(chart, source))
        assertNull(library.addPine(chart, source))
        assertEquals(2, chart.settings.value.indicators.size)
        assertNotEquals(chart.settings.value.indicators[0].id, chart.settings.value.indicators[1].id)
        val saved = library.settings.value.scripts.single()
        assertEquals("中文指标", saved.title)
        assertTrue(library.toggleFavorite(saved.id))
        assertTrue(library.toggleFavorite(IndicatorKind.MACD))
        assertTrue(chart.update { emptyList() })
        val restored = IndicatorLibrary(store)
        assertEquals(saved.copy(favorite = true), restored.settings.value.scripts.single())
        assertTrue(IndicatorKind.MACD in restored.settings.value.favorites)
        assertTrue(IndicatorController(store).settings.value.indicators.isEmpty())
        val otherChart = IndicatorController(MemorySnapshotStore())
        assertNull(restored.addPine(otherChart, restored.settings.value.scripts.single().source))
        assertEquals(source, otherChart.settings.value.indicators.single().pineSource)
    }

    @Test fun normalWindowsTextEncodingsKeepThePineCodeIntact() {
        val utf8 = "\uFEFF$source".encodeToByteArray()
        assertEquals(source, decodePineFile("Study.PINE", utf8))
        val utf16 = byteArrayOf(255.toByte(), 254.toByte()) + source.flatMap {
            listOf(it.code.toByte(), (it.code shr 8).toByte())
        }.toByteArray()
        assertEquals(source, decodePineFile("Study.txt", utf16))
        assertFailsWith<IllegalArgumentException> { decodePineFile("Study.csv", utf8) }
        assertFailsWith<IllegalArgumentException> { decodePineFile("Study.pine", ByteArray(MAX_PINE_FILE_BYTES + 1)) }
        assertFailsWith<IllegalArgumentException> { decodePineFile("Study.txt", byteArrayOf(0xC0.toByte(), 0xAF.toByte())) }
    }

    @Test fun installedLibrariesValidateAndPersistByExactVersion() = runTest {
        val store = MemorySnapshotStore()
        val library = IndicatorLibrary(store)
        val chart = IndicatorController(store)
        val dependency = "//@version=6\nlibrary(\"Dependency\")\nexport value(float x) => x + 1"
        val module = "//@version=6\nlibrary(\"Levels\")\nimport Test/Dependency/1 as dep\nexport level(float x) => dep.value(x)"
        val indicator = source.replace("plot(close)", "import Test/Levels/2\nplot(Levels.level(close))")

        assertTrue(library.addPine(chart, indicator)?.contains("Test/Levels/2") == true)
        assertTrue(library.installPineLibrary("Test/Levels/2", module)?.contains("Test/Dependency/1") == true)
        assertTrue(library.settings.value.pineLibraries.isEmpty())
        assertNull(library.installPineLibrary("Test/Dependency/1", dependency))
        assertNull(library.installPineLibrary("Test/Levels/2", module))
        assertNull(library.installPineLibrary("Test/Levels/2", module))
        assertTrue(library.installPineLibrary("Test/Levels/2", "$module\n// edit")?.contains("新的版本号") == true)
        val restored = IndicatorLibrary(store)
        assertEquals(mapOf("Test/Dependency/1" to dependency, "Test/Levels/2" to module), restored.settings.value.pineLibraries)
        assertNull(restored.addPine(chart, indicator))
        assertEquals(indicator, chart.settings.value.indicators.single().pineSource)
    }
}
