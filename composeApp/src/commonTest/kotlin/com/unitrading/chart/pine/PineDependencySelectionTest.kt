package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class PineDependencySelectionTest {
    private val header = "//@version=6\nindicator(\"Scope\")\n"
    private val source = header + "import Local/Wrapper/1 as w\nplot(w.read())"
    private val wrapper = "//@version=6\nlibrary(\"Wrapper\")\nimport Local/Core/01 as c\nexport read() => c.read()"
    private val core = """
        //@version=6
        library("Core")
        export read() => close
        export left() => chart.left_visible_bar_time
        export kind() => chart.is_heikinashi
    """.trimIndent()
    private val installed = mapOf("Local/Wrapper/1" to wrapper, "Local/Core/1" to core)
    private val unrelated = mapOf("Local/Core/2" to "// different version")

    @Test fun onlyDirectAndTransitiveImportsBelongToTheWorker() = runTest {
        val cache = PineCompileCache()
        val cold = cache.chartLibraries(source, installed + unrelated)
        assertEquals(installed, cold.selected)
        assertTrue(cold.matches(installed))
        val script = cache.compile(source, cold.selected)
        assertEquals(cold, cache.chartLibraries(source, installed))
        assertSame(script, cache.compile(source, installed + unrelated))
        assertFalse(cold.matches(installed - "Local/Core/1"))
        assertFalse(cold.matches(installed + ("Local/Core/1" to core.replace("close", "open"))))
        val replaced = installed + ("Local/Wrapper/1" to wrapper.replace("/01", "/2")) + unrelated
        val changed = cache.chartLibraries(source, replaced)
        assertFalse(cold.matches(replaced))
        assertEquals(setOf("Local/Wrapper/1", "Local/Core/2"), changed.selected.keys)
    }

    @Test fun missingLibrariesAndBundledConflictsCanRecover() = runTest {
        val cache = PineCompileCache()
        val missing = cache.chartLibraries(source, installed - "Local/Core/1")
        assertFailsWith<PineException> { cache.compile(source, missing.selected) }
        assertFalse(missing.matches(installed))
        val builtIn = header + "import TradingView/ta/12 as tv\nplot(tv.er(close, 3))"
        val bundled = cache.chartLibraries(builtIn, installed)
        assertTrue(bundled.selected.isEmpty())
        cache.compile(builtIn, bundled.selected)
        val collision = mapOf("TradingView/RelativeValue/3" to "// conflicting source")
        assertFalse(bundled.matches(collision))
        val invalid = cache.chartLibraries(builtIn, collision)
        assertFailsWith<PineException> { cache.compile(builtIn, invalid.selected) }
        assertFalse(invalid.matches(emptyMap()))
        assertTrue(cache.chartLibraries(header + "plot(close) // import example", installed).selected.isEmpty())
    }

    @Test fun viewportAndChartTypeAffectOnlyReachedExports() {
        val script = compilePine(source, installed)
        val bars = List(4) { Candle(it * 60_000L, 1, 3, 1, 2) }
        val instrument = Instrument("TEST", "Test", "Stock", 0, tickValueMicrosPerLot = 1)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val first = PineChartContext(PineChartType.STANDARD, 0, 60_000)
        val second = PineChartContext(PineChartType.HEIKIN_ASHI, 60_000, 180_000)
        val result = assertNotNull(session.update(bars, false, true, chart = first))
        assertSame(result, session.update(bars, false, true, chart = second))
        val visible = compilePine(source, installed + ("Local/Wrapper/1" to wrapper.replace("c.read()", "c.left()")))
        assertEquals(PineChartContext(leftTime = second.leftTime, rightTime = second.rightTime), visible.chartContext(second))
        val typed = compilePine(source, installed + ("Local/Wrapper/1" to wrapper.replace("c.read()", "c.kind() ? 1 : 0")))
        assertEquals(PineChartContext(PineChartType.HEIKIN_ASHI), typed.chartContext(second))
    }

    @Test fun unusedRequestsAreStillCheckedButDoNotAllocateTargetCaches() {
        val ta = compilePine(header + "import TradingView/ta/12 as tv\nplot(tv.er(close, 3))")
        assertTrue(ta.securityTypes.isEmpty())
        val security = """request.security(syminfo.tickerid, "5", close)"""
        val linked = installed + ("Local/Core/1" to (core + "\nexport higher() => " + security))
        assertTrue(compilePine(source, linked).securityTypes.isEmpty())
        val active = linked + ("Local/Wrapper/1" to wrapper.replace("c.read()", "c.higher()"))
        val site = compilePine(source, active).securityTypes.keys.single()
        assertFalse("/definition:" in site)
        val malformed = installed + ("Local/Core/1" to (core + "\nexport higher() => request.security(true, 5, close)"))
        assertFailsWith<PineException> { compilePine(source, malformed) }
    }

    @Test fun dormantIntrabarDefinitionsDoNotPreventSafeRestores() {
        val extension = """
            export ticks() =>
                varip int count = 0
                count += 1
                count
            export isNew(bool flag = barstate.isnew) => flag
        """.trimIndent()
        val libraries = installed + ("Local/Core/1" to (core + "\n" + extension))
        fun active(expression: String) = compilePine(source,
            libraries + ("Local/Wrapper/1" to wrapper.replace("c.read()", expression))).usesIntrabarContext
        assertFalse(active("c.read()"))
        assertTrue(active("c.ticks()"))
        assertTrue(active("c.isNew() ? 1 : 0"))
        assertFalse(active("c.isNew(false) ? 1 : 0"))
        val record = header + "type Memory\n    varip float last = close\n"
        assertFalse(compilePine(record + "plot(barstate.isfirst ? close : open)").usesIntrabarContext)
        assertTrue(compilePine(record + "item = Memory.new()\nplot(item.last)").usesIntrabarContext)
    }

    @Test fun defaultValuesOnlySubscribeWhenCalledAndOmitted() {
        val text = header + """
            type Edge
                int stamp = chart.right_visible_bar_time
            read(bool kind = chart.is_heikinashi) => kind ? 1 : 0
            unused() => read()
        """.trimIndent() + "\n"
        val explicit = compilePine(text + "item = Edge.new(10)\nplot(item.stamp + read(false))")
        assertFalse(explicit.usesChartType)
        assertFalse(explicit.usesChartViewport)
        val omitted = compilePine(text + "item = Edge.new()\nplot(item.stamp + read())")
        assertTrue(omitted.usesChartType)
        assertTrue(omitted.usesChartViewport)
    }
}
