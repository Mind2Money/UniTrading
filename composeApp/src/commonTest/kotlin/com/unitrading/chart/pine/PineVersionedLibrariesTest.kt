package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class PineVersionedLibrariesTest {
    private val bars = List(3) { Candle(it * 60_000L, 1, 3, 1, 2) }
    private val instrument = Instrument("TEST", "Test", "Stock", 0, tickValueMicrosPerLot = 1)
    private val indicator = "//@version=6\nindicator(\"Consumer\")\n"
    private val root = indicator + "import A/Top/1\nplot(Top.sample())"
    private val top = "//@version=6\nlibrary(\"Top\")\nimport B/Leaf/1\nexport sample() => Leaf.value()"
    private val leaf = "//@version=5\nlibrary(\"Leaf\")\nexport value() => 5 / 2"
    private val registry = mapOf("A/Top/1" to top, "B/Leaf/1" to leaf)

    private fun values(script: PineScript) = runPine(script, bars, instrument, Timeframe.M1).plots.map { it.values.last() }

    @Test fun mixedSourcesUseTheirOwnDivisionBooleanAndIndexRules() {
        val old = leaf + "\nexport flag() =>\n    bool missing = na\n    nz(missing, true) ? 1 : 0"
        val source = root + "\nimport B/Leaf/1 as old\nplot(old.flag())\nplot(5 / 2)"
        val result = compilePine(source, registry + ("B/Leaf/1" to old))
        assertEquals(2, result.program.libraryLocations.size)
        assertEquals(listOf(2.0, 1.0, 2.5), values(result))
        val invalid = leaf.replace("5 / 2", "array.get(array.from(4, 5), -1)")
        val error = assertFailsWith<PineException> { values(compilePine(root, registry + ("B/Leaf/1" to invalid))) }
        assertEquals("B/Leaf/1", error.library)
        assertEquals(3, error.line)
        assertTrue("负数" in error.detail)
    }

    @Test fun convertedIndicatorCanCallModernLibraryWithoutRewritingItsSource() {
        val original = root.replace("version=6", "version=5") + "\nplot(5 / 2)"
        val staged = preparePineV5Import(original)
        assertFalse(staged.nativeV6)
        assertEquals(original.substringAfter('\n'), staged.source.substringAfter('\n'))
        assertFailsWith<PineException> { compilePine(original, registry) }
        val modern = leaf.replace("version=5", "version=6").replace("5 / 2", "array.get(array.from(5 / 2), -1)")
        val compiled = compilePine(staged.source, registry + ("B/Leaf/1" to modern))
        assertEquals(listOf(2.5, 2.0), values(compiled))
        val bad = modern.replace("array.get(array.from(5 / 2), -1)", "na(true) ? 0 : 1")
        val error = assertFailsWith<PineException> { compilePine(staged.source, registry + ("B/Leaf/1" to bad)) }
        assertEquals("B/Leaf/1", error.library)
        assertEquals(3, error.line)
    }

    @Test fun missingPathShowsTheFullChainAndSharedLeavesLoadOnce() = runTest {
        val sub = leaf.replace("export value() => 5 / 2", "import C/Base/1\nexport value() => Base.v()")
        val error = assertFailsWith<PineException> {
            stagePineLibraries(root, registry + ("B/Leaf/1" to sub)) { null }
        }
        assertTrue("A/Top/1 → B/Leaf/1 → C/Base/1" in error.detail)
        assertEquals("B/Leaf/1", error.library)
        assertEquals(3, error.line)
        var loads = 0
        val added = stagePineLibraries(root + "\nimport B/Leaf/01 as duplicate", emptyMap()) { loads++; registry[it] }
        assertEquals(registry, added)
        assertEquals(2, loads)
    }

    @Test fun concurrentChartsIgnoreUnrelatedLibrariesButInvalidateOnNestedChange() = runTest {
        val cache = PineCompileCache(maxCharacters = root.length + top.length + leaf.length)
        val scripts = List(8) { i ->
            async(Dispatchers.Default) { cache.compile(root, registry + ("Unused/Lib/1" to "unused$i")) }
        }.awaitAll()
        scripts.forEach { assertSame(scripts.first(), it) }
        val changed = cache.compile(root, registry + ("B/Leaf/1" to leaf.replace("5 / 2", "7 / 2")))
        assertNotSame(scripts.first(), changed)
        assertEquals(listOf(3.0), values(changed))
        assertFailsWith<PineException> { cache.compile(root, registry - "B/Leaf/1") }
        assertNotSame(scripts.first(), cache.compile(root, registry))
    }

    @Test fun cachedBundleCannotHideAConflictingSavedVersion() = runTest {
        val cache = PineCompileCache()
        val entry = indicator + "import TradingView/ta/12 as tv\nplot(tv.er(close, 2))"
        val valid = cache.compile(entry)
        val conflict = mapOf("TradingView/ta/12" to "//@version=6\nlibrary(\"ta\")\nexport er(float x, int n) => x")
        assertFailsWith<PineException> { cache.compile(entry, conflict) }
        assertFailsWith<PineException> { stagePineLibraries(entry, conflict) { null } }
        assertSame(valid, cache.compile(entry))
        assertFalse(valid.usesWallClock)
    }

    @Test fun onlyReachedDependenciesDisableCheckpointReuse() {
        val conditional = leaf + "\nexport clock() => timenow + last_bar_index"
        val libs = registry + ("B/Leaf/1" to conditional)
        val simple = compilePine(root, libs)
        assertFalse(simple.usesWallClock)
        assertFalse(simple.program.usesRightEdge)
        val timed = compilePine(root, libs + ("A/Top/1" to top.replace("Leaf.value()", "Leaf.clock()")))
        assertTrue(timed.usesWallClock)
        assertTrue(timed.program.usesRightEdge)
    }
}
