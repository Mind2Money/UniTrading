package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PineLibrariesTest {
    private val instrument = Instrument("TEST", "Test", "测试", 0, tickValueMicrosPerLot = 1)
    private val bars = List(10) { i -> Candle(i * 60_000L, i + 1L, i + 1L, i + 1L, i + 1L, 1) }

    private fun indicator(body: String) = "//@version=6\nindicator(\"Module consumer\")\n${body.trimIndent()}"
    private fun source(title: String, body: String) = "//@version=6\nlibrary(\"$title\")\n${body.trimIndent()}"
    private fun evaluate(body: String, libraries: Map<String, String>, context: PineSecurityContext? = null) =
        runPine(compilePine(indicator(body), libraries), bars, instrument, Timeframe.M1, security = context)

    @Test fun versionsKeepPrivateNamesAndCallSiteHistoriesIndependent() {
        val library = source("Signals", """
            export const int step = 2
            privateStep(int n) => n * step
            export scale(float x) => x + privateStep(1)
            export count(int base) =>
                var int state = base
                state += step
                state
            export shadow() =>
                int step = 99
                privateStep(step)
            plot(999)
        """)
        val libraries = mapOf("Author/Signals/1" to library, "Author/Signals/2" to library.replace("step = 2", "step = 3"))
        val result = evaluate("""
            import Author/Signals/1
            import Author/Signals/2 as later
            plot(Signals.scale(close))
            plot(later.scale(close))
            plot(Signals.count(0))
            plot(Signals.count(10))
            plot(later.count(0))
            plot(Signals.shadow())
            plot(later.step)
        """, libraries)
        assertEquals(7, result.plots.size)
        assertEquals(listOf(12.0, 13.0, 20.0, 30.0, 30.0, 198.0, 3.0), result.plots.map { it.values.last() })
        assertEquals(listOf(3.0, 4.0, 2.0, 12.0, 3.0, 198.0, 3.0), result.plots.map { it.values.first() })
        val error = assertFailsWith<PineException> {
            evaluate("import Author/Signals/1\nplot(Signals.privateStep(1))", libraries)
        }
        assertTrue(error.detail.contains("未导出 privateStep"))
    }

    @Test fun resolvesTransitiveTypeEnumAndMethodExports() {
        val base = source("Base", """
            export enum Mode
                basic
                doubled
            export type Level
                float value
            method readPrivate(Level self) => self.value
            export method scaled(Level self, Mode mode = Mode.basic) =>
                self.readPrivate() * (mode == Mode.doubled ? 2 : 1)
        """)
        val top = source("Top", """
            import Author/Base/1 as dep
            export make(float price) =>
                dep.Level level = dep.Level.new(price)
                array<dep.Level> levels = array.from(level)
                levels.get(0)
            export calculate(float price) => dep.scaled(make(price), dep.Mode.doubled)
        """)
        val libraries = mapOf("Author/Top/2" to top, "Author/Base/1" to base)
        val result = evaluate("""
            import Author/Top/2 as study
            import Author/Base/1 as model
            model.Level a = study.make(close)
            model.Mode mode = model.Mode.doubled
            plot(a.scaled())
            plot(model.scaled(a, mode))
            plot(study.calculate(close))
        """, libraries)
        assertEquals(listOf(10.0, 20.0, 20.0), result.plots.map { it.values.last() })
        assertFailsWith<PineException> { evaluate("""
            import Author/Top/2 as study
            plot(study.make(close).scaled())
        """, libraries) }
        assertFailsWith<PineException> { evaluate("""
            import Author/Base/1 as model
            plot(model.Level.new(close).readPrivate())
        """, libraries) }
    }

    @Test fun reportsLibraryAndOriginalSourceLineForMissingDependenciesAndCycles() {
        val entry = indicator("import Author/A/2 as a\nplot(a.value())")
        val a = source("A", "import Author/B/3 as b\nexport value() => b.value()")
        val b = source("B", "import Author/A/2 as a\nexport value() => a.value()")
        val missing = assertFailsWith<PineException> { compilePine(entry, mapOf("Author/A/2" to a)) }
        assertEquals("Author/A/2", missing.library)
        assertEquals(3, missing.line)
        assertTrue(missing.detail.contains("Author/B/3"))
        val cycle = assertFailsWith<PineException> { compilePine(entry, mapOf("Author/A/2" to a, "Author/B/3" to b)) }
        assertEquals("Author/B/3", cycle.library)
        assertEquals(3, cycle.line)
        assertTrue(cycle.detail.contains("循环依赖"))
        val broken = assertFailsWith<PineException> {
            compilePine(entry, mapOf("Author/A/2" to source("A", "export value() => nonexistent()")))
        }
        assertEquals("Author/A/2", broken.library)
        assertEquals(3, broken.line)
    }

    @Test fun runtimeErrorsIdentifyTheLibrarySource() {
        val library = source("Signals", """
            export read(float value) =>
                array<float> prices = array.from(value)
                prices.get(1)
        """)
        val error = assertFailsWith<PineException> {
            evaluate("import Author/Signals/1\nplot(Signals.read(close))", mapOf("Author/Signals/1" to library))
        }
        assertEquals("Author/Signals/1", error.library)
        assertEquals(5, error.line)
    }

    @Test fun libraryExportsCannotExposePrivateTypesOrCaptureParametersInRequestExpressions() {
        val path = "Author/Signals/1"
        val entry = indicator("import $path\nplot(close)")
        val privateType = source("Signals", """
            type Hidden
                float level
            export calculate() => array.from(Hidden.new(close))
        """)
        val typeError = assertFailsWith<PineException> { compilePine(entry, mapOf(path to privateType)) }
        assertEquals(path, typeError.library)
        assertTrue(typeError.detail.contains("导出类型 Hidden"))
        val capture = source("Signals", """
            read(float value) =>
                float price = value + 1
                request.security("", "5", price)
            export calculate(float value) => read(value)
        """)
        val captureError = assertFailsWith<PineException> { compilePine(entry, mapOf(path to capture)) }
        assertEquals(path, captureError.library)
        assertEquals(5, captureError.line)
    }

    @Test fun unusedLibraryExportsDoNotChangeTheConsumersExecutionRequirements() {
        val path = "Author/Mixed/1"
        val libraries = mapOf(path to source("Mixed", """
            export draw() => line.new(bar_index, open, bar_index, close)
            export volumeProfile() => request.footprint(1)
            export range() => high - low
        """))
        val entry = "//@version=6\nindicator(\"Consumer\", timeframe=\"5\")\nimport $path as mixed\n"
        val numeric = compilePine(entry + "plot(mixed.range())", libraries)
        assertTrue(!numeric.usesFootprint)
        val drawingError = assertFailsWith<PineException> { compilePine(entry + "mixed.draw()", libraries) }
        assertEquals(path, drawingError.library)
        assertEquals(3, drawingError.line)
    }

    @Test fun cacheSeparatesDifferentRegistriesWithTheSamePaths() = runTest {
        val scriptText = indicator("import Author/Signals/1\nplot(Signals.level())")
        val path = "Author/Signals/1"
        val first = mapOf(path to source("Signals", "export level() => close + 1"))
        val second = mapOf(path to source("Signals", "export level() => close + 2"))
        val a = pineCompileCache.compile(scriptText, first)
        val b = pineCompileCache.compile(scriptText, second)
        assertTrue(a === pineCompileCache.compile(scriptText, first.toMutableMap()))
        assertEquals(11.0, runPine(a, bars, instrument, Timeframe.M1).plots.single().values.last())
        assertEquals(12.0, runPine(b, bars, instrument, Timeframe.M1).plots.single().values.last())
    }

    @Test fun crossTimeframeExportsCarryDataObjectsAndTheirArrayFields() {
        val library = source("Samples", """
            export enum Mode
                average
            export type Price
                float last
            export type Sample
                Price lastPrice
                array<float> prices
                chart.point point
                Mode mode
            export read() =>
                var Price lastPrice = Price.new(close)
                var array<float> prices = array.from(close, open)
                lastPrice.last := close
                prices.set(0, close)
                prices.set(1, open)
                Sample.new(lastPrice, prices, chart.point.now(close), Mode.average)
            export higher(series string symbol, simple string frame) =>
                request.security(symbol, frame, read())
            export method mean(Sample self) => self.prices.avg()
        """)
        val libraries = mapOf("Author/Samples/1" to library)
        val five = listOf(Candle(0, 1, 5, 1, 5, 5), Candle(300_000, 6, 10, 6, 10, 5))
        val result = evaluate("""
            import Author/Samples/1 as p
            p.Sample s = p.higher("", "5")
            plot(na(s) ? na : s.mean())
            plot(na(s) ? na : s.lastPrice.last)
            plot(na(s) ? na : s.point.price)
            plot(na(s) ? na : s.mode == p.Mode.average ? 1 : 0)
        """, libraries, PineSecurityContext(mapOf(Timeframe.M5 to five), targetCache = PineTargetCache()))
        assertEquals(listOf(3.0, 5.0, 5.0, 1.0), result.plots.map { it.values[4] })
        assertEquals(listOf(8.0, 10.0, 10.0, 1.0), result.plots.map { it.values.last() })

        val lower = compilePine(indicator("""
            import Author/Samples/1 as p
            array<p.Sample> s = request.security_lower_tf("", "1", p.read())
            plot(s.size())
            plot(s.size() > 0 ? s.last().mean() : na)
        """), libraries)
        val lowerResult = runPine(lower, five.take(1), instrument, Timeframe.M5, security =
            PineSecurityContext(mapOf(Timeframe.M1 to bars), replay = true, asOf = 180_000L))
        assertEquals(listOf(3.0, 3.0), lowerResult.plots.map { it.values.single() })
    }

    @Test fun nestedImportedRequestsUseCatalogSymbolsAndReplayOnlyReadsRevealedPrices() {
        val other = instrument.copy(symbol = "FX:EURUSD")
        val key = other.symbol to Timeframe.M5
        val minuteKey = other.symbol to Timeframe.M1
        val code = compilePine(indicator("""
            import Author/Prices/1 as source
            frame = bar_index < 5 ? "1" : "5"
            plot(source.get("fx:eurusd", frame))
            plot(source.get("FX:EURUSD", "5"))
        """), mapOf("Author/Prices/1" to source("Prices", """
            lastMinute() => request.security("", "1", close)
            export get(series string symbol, series string frame) =>
                request.security(symbol, frame, lastMinute(), lookahead = barmerge.lookahead_on)
        """)))
        val minute = bars.mapIndexed { i, bar ->
            val price = if (i < 7) 101L + i else 9999L
            bar.copy(open = price, high = price, low = price, close = price)
        }
        val known = Candle(0, 101, 105, 101, 105, 5)
        val untrusted = Candle(300_000, 106, 9999, 106, 9999, 5)
        val future = Candle(600_000, 9999, 9999, 9999, 9999, 5)
        val cache = PineTargetCache()
        fun context(partial: Boolean) = PineSecurityContext(emptyMap(), replay = true, asOf = 420_000,
            instruments = listOf(other), crossFeeds = mapOf(minuteKey to minute, key to listOf(known,
                if (partial) untrusted.copy(close = 107, high = 107, volume = 2) else untrusted, future)),
            targetCache = cache, replayCrossPartialFrames = if (partial) setOf(key) else emptySet())
        val replay = context(false)
        val result = runPine(code, bars.take(7), instrument, Timeframe.M1, security = replay)
        assertEquals(setOf(key, minuteKey), replay.crossRequested)
        assertEquals(listOf(105.0, 105.0), result.plots.map { it.values.last() })
        val partial = runPine(code, bars.take(7), instrument, Timeframe.M1, security = context(true))
        assertEquals(listOf(107.0, 107.0), partial.plots.map { it.values.last() })
        assertTrue(partial.plots.all { plot -> plot.values.none { it > 107.0 } })
    }
}
