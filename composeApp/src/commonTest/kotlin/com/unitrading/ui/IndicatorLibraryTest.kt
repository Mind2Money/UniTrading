package com.unitrading.ui

import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.SnapshotStore
import com.unitrading.chart.IndicatorConfig
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.PineLibraryPack
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.PineRealtimeSession
import com.unitrading.chart.pine.compilePine
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndicatorLibraryTest {
    private val source = "//@version=6\nindicator(\"中文指标\", overlay=true)\nplot(close)"

    @Test fun addsOnlyCompiledSourcesAndKeepsThemAvailableAfterRemoval() = runTest {
        val store = MemorySnapshotStore().apply { write("indicator-library-v1", """{"favorites":["MACD"]}""") }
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
        assertTrue(chart.update { emptyList() })
        val restored = IndicatorLibrary(store)
        assertEquals(saved.copy(favorite = true), restored.settings.value.scripts.single())
        assertTrue(IndicatorKind.MACD in restored.settings.value.favorites)
        assertTrue(IndicatorController(store).settings.value.indicators.isEmpty())
        val otherChart = IndicatorController(MemorySnapshotStore())
        assertNull(restored.addPine(otherChart, restored.settings.value.scripts.single().source))
        assertEquals(source, otherChart.settings.value.indicators.single().pineSource)
    }

    @Test fun longSourceImportsCompilesAndReloadsWithoutTruncation() = runTest {
        val code = "$source\n//" + "大".repeat(200_000)
        val store = MemorySnapshotStore()
        val decoded = decodePineFile("Large.pine", code.encodeToByteArray())
        assertNull(IndicatorLibrary(store).addPine(IndicatorController(store), decoded))
        assertEquals(code, IndicatorLibrary(store).settings.value.scripts.single().source)
        assertEquals(code, IndicatorController(store).settings.value.indicators.single().pineSource)
        assertFailsWith<IllegalArgumentException> { decodePineFile("Large.pine", ByteArray(262_145) { 65 }) }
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

    @Test fun addingAnIndicatorInstallsOnlyItsMissingPackedDependencies() = runTest {
        val store = MemorySnapshotStore()
        val fetched = mutableListOf<String>()
        val resources = mapOf(
            "Test/Levels/1" to "//@version=6\nlibrary(\"Levels\")\nimport Test/Value/2 as value\nexport level(float x) => value.get(x)",
            "Test/Value/2" to "//@version=6\nlibrary(\"Value\")\nexport get(float x) => x + 1",
        )
        val library = IndicatorLibrary(store) { path -> fetched.add(path); resources[path] }
        val chart = IndicatorController(store)
        val study = source.replace("plot(close)", "import Test/Levels/1\nimport Test/Value/2\nplot(Levels.level(Value.get(close)))")
        assertNull(library.addPine(chart, study))
        assertEquals(listOf("Test/Levels/1", "Test/Value/2"), fetched)
        assertEquals(resources, library.settings.value.pineLibraries)

        val restored = IndicatorLibrary(store) { error("Already installed: $it") }
        assertEquals(study, restored.settings.value.scripts.single().source)
        assertNull(restored.addPine(chart, study))
        assertEquals(2, chart.settings.value.indicators.size)
    }

    @Test fun missingAndInvalidDependenciesDoNotSaveAnIncompleteInstall() = runTest {
        val store = MemorySnapshotStore()
        val chart = IndicatorController(store)
        val library = IndicatorLibrary(store) { path ->
            if (path == "Test/Levels/1") "//@version=6\nlibrary(\"Levels\")\nimport Test/Missing/1\nexport level(float x) => x"
            else null
        }
        val failure = library.addPine(chart, source.replace("plot(close)",
            "import Test/Levels/1\nimport Test/Absent/2\nplot(close)")).orEmpty()
        assertTrue(failure.contains("Test/Missing/1") && failure.contains("Test/Absent/2"), failure)
        assertTrue(library.settings.value.pineLibraries.isEmpty())

        val validPack = IndicatorLibrary(store) { "//@version=6\nlibrary(\"Levels\")\nexport level(float x) => x" }
        assertTrue(validPack.addPine(chart, source.replace("plot(close)", "import Test/Levels/1\nplot(unknown)"))
            ?.contains("unknown") == true)
        assertTrue(validPack.settings.value.pineLibraries.isEmpty())
        assertTrue(validPack.settings.value.scripts.isEmpty())
        assertTrue(chart.settings.value.indicators.isEmpty())
    }

    @Test fun conditionalAveragesLoadsFromThePackWithTheOriginalImport() = runTest {
        val store = MemorySnapshotStore()
        val library = IndicatorLibrary(store)
        val chart = IndicatorController(store)
        val path = "PineCoders/ConditionalAverages/1"
        val study = source.replace("plot(close)", "import $path as pc\nplot(pc.totalForTimeWhen(volume, 604800000, true))")
        assertNull(library.addPine(chart, study))
        assertEquals(setOf(path), library.settings.value.pineLibraries.keys)
        assertEquals(study, chart.settings.value.indicators.single().pineSource)
        val script = compilePine(study, IndicatorLibrary(store).settings.value.pineLibraries)
        val instrument = Instrument("TEST", "Test", "Futures", 0, tickValueMicrosPerLot = 1)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val warm = List(5000) { i -> Candle(i * 60_000L, 10, 10, 10, 10, 2) }
        assertEquals(10_000.0, session.update(warm, realtime = true, lastConfirmed = true)?.plots?.single()?.values?.last())
        val live = warm + Candle(5000 * 60_000L, 10, 10, 10, 10, 3)
        assertEquals(10_003.0, session.update(live, realtime = true, lastConfirmed = false)?.plots?.single()?.values?.last())
        val revised = warm + live.last().copy(volume = 4)
        assertEquals(10_004.0, session.update(revised, realtime = true, lastConfirmed = false)?.plots?.single()?.values?.last())
    }

    @Test fun editorAndRestoreResolveTheSameDependenciesBeforeChangingTheChart() = runTest {
        val store = MemorySnapshotStore()
        val path = "Test/Levels/1"
        val body = "//@version=6\nlibrary(\"Levels\")\nexport level(float x) => x + 1"
        val shelf = IndicatorLibrary(store) { if (it == path) body else null }
        val chart = IndicatorController(store, shelf)
        assertNull(shelf.addPine(chart, source))
        val original = chart.settings.value
        val before = original.indicators.single()
        val edited = source.replace("plot(close)", "import $path\nplot(Levels.level(close))")
        assertEquals("中文指标", shelf.compileDraft(edited, emptyMap()).title)
        assertTrue(shelf.settings.value.pineLibraries.isEmpty())
        val missing = edited.replace(path, "Test/Levels/2")
        assertFalse(chart.update { listOf(before.copy(pineSource = missing)) })
        assertTrue(chart.error.value.orEmpty().contains("Test/Levels/2"))
        assertEquals(original, chart.settings.value)

        assertTrue(chart.update { listOf(before.copy(pineSource = edited)) })
        assertEquals(mapOf(path to body), shelf.settings.value.pineLibraries)
        assertTrue(chart.undo())
        assertEquals(original, chart.settings.value)
        assertTrue(chart.redo())
        val saved = chart.settings.value
        assertEquals(edited, saved.indicators.single().pineSource)
        val invalid = before.copy(id = "invalid", pineSource = missing)
        val persisted = store.read("indicators-v1")
        assertFalse(chart.apply(IndicatorSettings(saved.indicators + invalid)))
        assertEquals(persisted, store.read("indicators-v1"))
        assertEquals(saved, chart.settings.value)

        val restored = IndicatorController(store, IndicatorLibrary(store))
        restored.restorePine()
        assertNull(restored.error.value)
        assertEquals(saved, restored.settings.value)
    }

    @Test fun dependencyAndChartWriteFailuresPreserveTheLastUsableState() = runTest {
        val storage = MemorySnapshotStore()
        var failureKey: String? = null
        val store = object : SnapshotStore by storage {
            override fun write(key: String, value: String) {
                if (key == failureKey) error("simulated storage failure")
                storage.write(key, value)
            }
        }
        val path = "Test/Levels/1"
        val body = "//@version=6\nlibrary(\"Levels\")\nexport level(float x) => x + 1"
        val shelf = IndicatorLibrary(store) { if (it == path) body else null }
        val chart = IndicatorController(store, shelf)
        assertNull(shelf.addPine(chart, source))
        val previous = chart.settings.value
        val persisted = storage.read("indicators-v1")
        val edited = source.replace("plot(close)", "import $path\nplot(Levels.level(close))")
        val edit = { configs: List<IndicatorConfig> -> listOf(configs.single().copy(pineSource = edited)) }
        failureKey = "indicator-library-v1"
        assertFalse(chart.update(edit = edit))
        assertTrue(shelf.settings.value.pineLibraries.isEmpty())
        failureKey = "indicators-v1"
        assertFalse(chart.update(edit = edit))
        assertEquals(previous, chart.settings.value)
        assertEquals(persisted, storage.read("indicators-v1"))
        assertTrue(chart.canUndo.value)
        assertFalse(chart.canRedo.value)
        failureKey = null
        assertTrue(chart.update(edit = edit))
        assertEquals(edited, chart.settings.value.indicators.single().pineSource)
    }

    @Test fun rejectsAChangedPackSourceBeforeSavingIt() = runTest {
        val path = "Test/Levels/1"
        val pack = PineLibraryPack { resource ->
            if (resource.endsWith("/index.json")) """
                [{"path":"$path","upstream":"https://example.com/source","license":"test",
                  "upstreamPineVersion":6,"adaptation":1,"sha256":"${"0".repeat(64)}"}]
            """.trimIndent().encodeToByteArray()
            else "//@version=6\nlibrary(\"Levels\")\nexport level(float x) => x".encodeToByteArray()
        }
        val store = MemorySnapshotStore()
        val library = IndicatorLibrary(store, pack::source)
        val study = source.replace("plot(close)", "import $path\nplot(Levels.level(close))")
        val failure = library.addPine(IndicatorController(store), study).orEmpty()
        assertTrue(failure.contains(path) && failure.contains("校验失败"), failure)
        assertTrue(library.settings.value.pineLibraries.isEmpty())
    }
}
